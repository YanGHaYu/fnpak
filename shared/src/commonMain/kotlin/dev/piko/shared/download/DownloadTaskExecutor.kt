@file:JvmMultifileClass
@file:JvmName("PikoDownloadCoordinatorKt")

package dev.piko.shared.download

import dev.piko.data.auth.DownloadConcurrencyDefaults
import dev.piko.data.auth.PikoUserPreferences
import dev.piko.download.DownloadStatus
import dev.piko.download.DownloadTask
import dev.piko.shared.data.LeasedFile
import dev.piko.shared.data.PikoClientProvider
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.i18n.tr
import dev.piko.shared.log.PikoLog
import dev.piko.shared.log.logFailure
import dev.piko.shared.log.logFile
import dev.piko.shared.log.logFolder
import dev.piko.shared.media.ORIGINAL_QUALITY
import dev.piko.shared.media.PikoMediaRepository
import dev.piko.shared.media.TRANSCODE_GONE_MESSAGE
import dev.piko.shared.media.cache.PersistentFileStore
import dev.piko.shared.media.cache.PikoFileCachePool
import dev.piko.shared.notice.PikoErrorMapper
import dev.piko.shared.util.PikoLock
import dev.piko.shared.util.withPikoLock
import io.github.nihildigit.pikpak.BandwidthLimiter
import io.github.nihildigit.pikpak.StreamRole
import kotlin.jvm.JvmMultifileClass
import kotlin.jvm.JvmName
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class DownloadTaskExecutor(
    private val clientProvider: PikoClientProvider,
    private val preferences: PikoUserPreferences,
    private val scope: CoroutineScope,
    private val segmentDownloader: PikoSegmentDownloader?,
    private val mediaRepository: PikoMediaRepository?,
    private val fileCachePool: PikoFileCachePool,
    private val store: DownloadQueueStore,
    /** 服务端注入的分段直链实现；桌面端为 null，继续走 SDK 稀疏暂存。 */
    private val directDownloader: PikoDirectDownloader? = null,
) {
    private val jobs = MutableStateFlow<Map<String, Job>>(emptyMap())
    private val limiter = BandwidthLimiter()
    private val queueLock = Mutex()
    private val partialPlaybackEpoch = MutableStateFlow(0L)
    private var lastGroup: String? = null
    /** 自动重试的次数与「本轮起点 + 退避时长」（进程内状态；重启后归零，靠续传不受影响）。 */
    private val retryAttempts = mutableMapOf<String, Int>()
    private val retryDeadlines = mutableMapOf<String, Pair<TimeMark, Long>>()
    /**
     * 每次启动分配单调递增的代际号：暂停后立刻继续时，旧取消协程收尾写回的状态
     * 必须被丢弃，否则会把新一轮的 DOWNLOADING/PENDING 覆盖回 PAUSED/FAILED。
     * 自动重试会频繁重启任务，这个竞态比没有重试时更容易触发。
     */
    private val attemptLock = PikoLock()
    private var nextAttemptId = 0L
    private val activeAttempts = HashMap<String, Long>()
    /** 取消前钩子（测试用）：在锁内确认代际后、写回 PAUSED 之前执行。 */
    internal var beforeCancellationPublish: (suspend (taskId: String, attemptId: Long) -> Unit)? = null
    @kotlin.concurrent.Volatile
    private var maxParallel: Int = DownloadConcurrencyDefaults.sanitize(preferences.currentSnapshot.maxConcurrentDownloads)

    private fun isAttemptCurrent(taskId: String, attemptId: Long): Boolean =
        withPikoLock(attemptLock) { activeAttempts[taskId] == attemptId }

    private fun updateTaskForAttempt(
        taskId: String,
        attemptId: Long,
        transform: (DownloadTask) -> DownloadTask,
    ): Boolean {
        var updated = false
        withPikoLock(attemptLock) {
            if (activeAttempts[taskId] != attemptId) return false
            store.updateTask(taskId) { current ->
                updated = true
                transform(current)
            }
        }
        return updated
    }

    fun isJobActive(taskId: String): Boolean = jobs.value[taskId]?.isActive == true

    fun notifyPartialPlaybackLookup(fileId: String): DownloadTask? =
        store.tasks.value.values.firstOrNull {
            it.fileId == fileId && store.belongsToCurrent(it) &&
                !it.isSegment && it.mediaId == null && it.status != DownloadStatus.COMPLETED && it.sparseCache
        }?.also { partialPlaybackEpoch.update { epoch -> epoch + 1L } }

    fun startBackgroundLoops() {
        launchProgressAndSpeedSampler()
        // 队列自愈：调度全靠事件驱动，漏一次唤醒任务就会永久停在 PENDING，定期做一致性检查兜底。
        // 只清「协程已结束」的残留登记并补一次调度，不干预任何正在跑的下载。
        scope.launch {
            while (true) {
                delay(QUEUE_WATCHDOG_INTERVAL_MS)
                store.awaitRestoreCompleted()
                reconcileQueue()
            }
        }
        scope.launch {
            combine(preferences.snailModeFlow, clientProvider.currentClient) { mode, client -> mode to client }
                .collect { (mode, client) ->
                    limiter.bytesPerSecond = if (mode.enabled) mode.downloadKiBps * 1024L else null
                    client?.downloadLimiter?.bytesPerSecond = limiter.bytesPerSecond
                }
        }
        scope.launch {
            preferences.maxConcurrentDownloadsFlow
                .map(DownloadConcurrencyDefaults::sanitize)
                .distinctUntilChanged()
                .collect { limit ->
                    maxParallel = limit
                    rebalanceConcurrency(limit)
                }
        }
        scope.launch {
            try {
                store.restore()
            } finally {
                store.completeRestore()
            }
            store.resumeListings(::isJobActive, ::pumpQueue)
            runSuspendCatching { fileCachePool.prune() }
                .logFailure(DOWNLOAD_LOG_TAG, "Failed to prune orphan download caches on startup")
            store.persistOnStructuralChange()
        }
        scope.launch {
            clientProvider.currentClient.map { it?.account }.distinctUntilChanged().collect {
                store.awaitRestoreCompleted()
                val currentTasks = store.tasks.value.values
                val runningTasks = currentTasks.count { task -> isJobActive(task.taskId) && !store.belongsToCurrent(task) }
                val foreignBatches = currentTasks
                    .filter { (it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING) && !store.belongsToCurrent(it) }
                    .mapNotNull { it.batch?.id }
                    .distinct()
                val deferredSinglePending = currentTasks.count {
                    it.status == DownloadStatus.PENDING && it.batch == null && !store.belongsToCurrent(it)
                }
                val pausedListings = store.pauseForeignListings(listingLeftAccountMessage)
                if (runningTasks > 0 || foreignBatches.isNotEmpty() || pausedListings > 0 || deferredSinglePending > 0) {
                    PikoLog.i(
                        DOWNLOAD_LOG_TAG,
                        "Account switched: pausing running=$runningTasks, batches=${foreignBatches.size}, listings=$pausedListings, deferredSinglePending=$deferredSinglePending",
                    )
                }
                foreignBatches.forEach { pauseBatchInternal(it, log = false) }
                store.tasks.value.values.filter { task -> isJobActive(task.taskId) && !store.belongsToCurrent(task) }
                    .forEach { task -> pauseDownloadInternal(task.taskId, log = false) }
                store.resumeListings(::isJobActive, ::pumpQueue)
                resumeInterruptedTasks()
            }
        }
    }

    private fun launchProgressAndSpeedSampler() {
        scope.launch {
            val samples = mutableMapOf<String, ArrayDeque<Pair<TimeMark, Long>>>()
            var observedPlaybackEpoch = partialPlaybackEpoch.value
            while (true) {
                combine(store.tasks, partialPlaybackEpoch) { tasks, epoch ->
                    hasActiveWholeDownload(tasks) || epoch != observedPlaybackEpoch
                }.first { it }

                samples.clear()
                var previousTick = TimeSource.Monotonic.markNow()
                var logMark = previousTick
                for ((path, snapshot) in fileCachePool.progressSnapshot()) {
                    samples[path] = ArrayDeque<Pair<TimeMark, Long>>().apply {
                        addLast(previousTick to snapshot.deliveredBytes)
                    }
                }
                var playbackGraceTicks = if (partialPlaybackEpoch.value != observedPlaybackEpoch) {
                    observedPlaybackEpoch = partialPlaybackEpoch.value
                    PLAYBACK_WAKE_GRACE_TICKS
                } else {
                    0
                }

                while (true) {
                    delay(PROGRESS_INTERVAL_MS)
                    val latestEpoch = partialPlaybackEpoch.value
                    if (latestEpoch != observedPlaybackEpoch) {
                        observedPlaybackEpoch = latestEpoch
                        playbackGraceTicks = PLAYBACK_WAKE_GRACE_TICKS
                    } else if (playbackGraceTicks > 0) {
                        playbackGraceTicks--
                    }

                    val snapshots = fileCachePool.progressSnapshot()
                    val now = TimeSource.Monotonic.markNow()
                    val speeds = if (snapshots.isEmpty()) {
                        emptyMap()
                    } else {
                        snapshots.mapValues { (path, snapshot) ->
                            val window = samples.getOrPut(path) {
                                ArrayDeque<Pair<TimeMark, Long>>().apply { addLast(previousTick to 0L) }
                            }
                            window.addLast(now to snapshot.deliveredBytes)
                            while (window.size > 2 && window.first().first.elapsedNow().inWholeMilliseconds > SPEED_WINDOW_MS) {
                                window.removeFirst()
                            }
                            val (mark, bytes) = window.first()
                            (snapshot.deliveredBytes - bytes).coerceAtLeast(0) * 1000 / mark.elapsedNow().inWholeMilliseconds.coerceAtLeast(1)
                        }
                    }
                    samples.keys.retainAll(snapshots.keys)
                    previousTick = now

                    if (snapshots.isNotEmpty()) {
                        store.updateTasks { tasks ->
                            val primary = HashMap<String, String>()
                            for (task in tasks.values) {
                                if (task.status == DownloadStatus.DOWNLOADING && task.sparseCache && !task.isSegment) {
                                    val id = task.cacheIdentity
                                    val existing = primary[id]
                                    if (existing == null || task.taskId < existing) {
                                        primary[id] = task.taskId
                                    }
                                }
                            }
                            var changed: MutableList<Pair<String, DownloadTask>>? = null
                            for (task in tasks.values) {
                                if (!task.sparseCache || task.isSegment || task.status == DownloadStatus.COMPLETED) continue
                                val identity = task.cacheIdentity
                                val snapshot = snapshots[identity] ?: continue
                                val speed = if (primary[identity] == task.taskId) speeds[identity] ?: 0L else 0L
                                if (snapshot.heldBytes != task.downloadedBytes || speed != task.speedBytesPerSec) {
                                    if (changed == null) changed = ArrayList()
                                    changed.add(task.taskId to task.copy(downloadedBytes = snapshot.heldBytes, speedBytesPerSec = speed))
                                }
                            }
                            if (changed == null) tasks else tasks + changed
                        }
                    }

                    if (logMark.elapsedNow().inWholeMilliseconds >= LOG_INTERVAL_MS) {
                        val activeIdentities = store.tasks.value.values
                            .filter { it.status == DownloadStatus.DOWNLOADING && it.sparseCache && !it.isSegment }
                            .mapTo(HashSet()) { it.cacheIdentity }
                        if (activeIdentities.isNotEmpty()) {
                            val activeSpeed = activeIdentities.sumOf { speeds[it] ?: 0L }
                            PikoLog.d(
                                DOWNLOAD_LOG_TAG,
                                "Active downloads: speed=$activeSpeed B/s, activeCaches=${activeIdentities.size}, poolEntries=${snapshots.size}",
                            )
                        }
                        logMark = TimeSource.Monotonic.markNow()
                    }

                    val currentTasks = store.tasks.value
                    if (
                        !hasActiveWholeDownload(currentTasks) &&
                        !hasOpenTrackedCache(currentTasks, snapshots) &&
                        playbackGraceTicks == 0 &&
                        partialPlaybackEpoch.value == observedPlaybackEpoch
                    ) {
                        samples.clear()
                        break
                    }
                }
            }
        }
    }

    private fun hasActiveWholeDownload(tasks: Map<String, DownloadTask>): Boolean =
        tasks.values.any { it.status == DownloadStatus.DOWNLOADING && !it.isSegment }

    private fun hasOpenTrackedCache(
        tasks: Map<String, DownloadTask>,
        snapshots: Map<String, PikoFileCachePool.Snapshot>,
    ): Boolean = snapshots.isNotEmpty() && tasks.values.any {
        it.sparseCache && !it.isSegment && it.status != DownloadStatus.COMPLETED && it.cacheIdentity in snapshots
    }

    private fun resumeInterruptedTasks() {
        val client = clientProvider.currentClient.value ?: return
        client.downloadLimiter.bytesPerSecond = limiter.bytesPerSecond
        val resumedCount = store.resumeInterruptedForAccount(client.account)
        if (resumedCount > 0) {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Resumed $resumedCount interrupted download tasks for active account")
        }
        pumpQueue()
    }

    /**
     * 可恢复的传输失败（冷归档唤醒、BodyStall、直链过期、429/5xx）不落 FAILED：
     * 回到排队，等退避时间到了自动再试，块缓存里已经落盘的部分会跳过。
     * 超过 [MAX_DOWNLOAD_RETRIES] 次才返回 null，交给调用方按失败收尾。
     */
    private suspend fun scheduleAutoRetry(taskId: String, attemptId: Long, error: Throwable): RetryPlan? {
        val reactivating = PikoErrorMapper.isReactivating(error)
        val plan = queueLock.withLock {
            val attempt = (retryAttempts[taskId] ?: 0) + 1
            if (attempt > MAX_DOWNLOAD_RETRIES) {
                retryAttempts.remove(taskId)
                retryDeadlines.remove(taskId)
                return@withLock null
            }
            retryAttempts[taskId] = attempt
            val waitMs = retryDelayMs(attempt, reactivating)
            val plan = RetryPlan(attempt, waitMs, reactivating)
            retryDeadlines[taskId] = TimeSource.Monotonic.markNow() to waitMs
            // 提示要和退避起点在同一把锁内写入：pumpQueue 把「提示为空」当作手动重试，
            // 若先放出锁再写提示，中间被调度一次就会绕过退避。
            // 同时按代际号校验：已被新一轮取代的尝试不能再把状态写回 PENDING。
            val published = updateTaskForAttempt(taskId, attemptId) {
                it.copy(
                    status = DownloadStatus.PENDING,
                    speedBytesPerSec = 0L,
                    errorMessage = retryHint(plan),
                )
            }
            if (!published) {
                retryAttempts.remove(taskId)
                retryDeadlines.remove(taskId)
                return@withLock null
            }
            plan
        } ?: return null
        PikoLog.i(
            DOWNLOAD_LOG_TAG,
            "Download auto-retry ${plan.attempt}/$MAX_DOWNLOAD_RETRIES in ${plan.waitMs}ms: " +
                "task=$taskId, reason=${PikoErrorMapper.download(error)}, detail=${error::class.simpleName}: ${error.message}",
        )
        scope.launch {
            delay(plan.waitMs)
            pumpQueue()
        }
        return plan
    }

    private suspend fun clearRetryState(taskId: String) {
        queueLock.withLock {
            retryAttempts.remove(taskId)
            retryDeadlines.remove(taskId)
        }
    }

    private fun retryDelayMs(attempt: Int, reactivating: Boolean): Long {
        val base = if (reactivating) RETRY_REACTIVATING_BASE_MS else RETRY_BASE_MS
        val cap = if (reactivating) RETRY_REACTIVATING_MAX_MS else RETRY_MAX_MS
        var wait = base
        repeat(attempt - 1) { wait = (wait * 2).coerceAtMost(cap) }
        return wait.coerceAtMost(cap)
    }

    private fun retryHint(plan: RetryPlan): String {
        val attempt = "${plan.attempt}/$MAX_DOWNLOAD_RETRIES"
        val wait = plan.waitSeconds
        return if (plan.reactivating) {
            tr(
                "云端正在唤醒该文件，约 $wait 秒后自动重试（第 $attempt 次）",
                "The cloud is reactivating this file; retrying automatically in ${wait}s (attempt $attempt)",
                "クラウドがこのファイルを復元中です。約 ${wait} 秒後に自動で再試行します（$attempt 回目）",
                "클라우드에서 파일을 복구 중입니다. 약 ${wait}초 후 자동으로 다시 시도합니다($attempt 회차)",
                "雲端正在喚醒該檔案，約 $wait 秒後自動重試（第 $attempt 次）",
            )
        } else {
            tr(
                "云端暂时不可用，约 $wait 秒后自动重试（第 $attempt 次）",
                "The cloud is temporarily unavailable; retrying automatically in ${wait}s (attempt $attempt)",
                "クラウドが一時的に利用できません。約 ${wait} 秒後に自動で再試行します（$attempt 回目）",
                "클라우드를 일시적으로 사용할 수 없습니다. 약 ${wait}초 후 자동으로 다시 시도합니다($attempt 회차)",
                "雲端暫時無法使用，約 $wait 秒後自動重試（第 $attempt 次）",
            )
        }
    }

    private data class RetryPlan(val attempt: Int, val waitMs: Long, val reactivating: Boolean) {
        val waitSeconds: Long get() = (waitMs / 1000).coerceAtLeast(1)
    }

    /** 所有批次与单文件共用并发上限 [maxParallel]，各组轮流获得位置；已取消但仍在收尾的协程不占并发槽位。 */
    fun pumpQueue() {
        scope.launch {
            queueLock.withLock {
                val activeCount = jobs.value.values.count { it.isActive }
                var slots = (maxParallel - activeCount).coerceAtLeast(0)
                val pending = store.tasks.value.values.filter {
                    it.status == DownloadStatus.PENDING && store.belongsToCurrent(it) && !isJobActive(it.taskId)
                }.filter { task ->
                    // 自动重试的退避期没到就继续等；用户手动重试/恢复会清掉 errorMessage，立即放行
                    val (mark, waitMs) = retryDeadlines[task.taskId] ?: return@filter true
                    val ready = mark.elapsedNow().inWholeMilliseconds >= waitMs || task.errorMessage == null
                    if (ready) retryDeadlines.remove(task.taskId)
                    ready
                }.sortedWith(compareBy({ it.createdAtMs }, { it.fileName }))
                    .groupBy { it.batch?.id ?: "single" }.mapValues { it.value.toMutableList() }.toMutableMap()
                while (slots > 0 && pending.isNotEmpty()) {
                    val keys = pending.keys.toList()
                    val previous = keys.indexOf(lastGroup)
                    val key = keys[(previous + 1) % keys.size]
                    val next = pending.getValue(key).removeAt(0)
                    if (pending.getValue(key).isEmpty()) pending.remove(key)
                    lastGroup = key
                    var claimedTask: DownloadTask? = null
                    var claimedAttemptId = 0L
                    withPikoLock(attemptLock) {
                        store.updateTask(next.taskId) { current ->
                            if (current.status == DownloadStatus.PENDING && store.belongsToCurrent(current) && !isJobActive(next.taskId)) {
                                val nextId = ++nextAttemptId
                                activeAttempts[next.taskId] = nextId
                                claimedAttemptId = nextId
                                // 重新开跑就把上一轮的重试提示清掉，避免「下载中」还挂着「稍后自动重试」
                                current.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null).also { claimedTask = it }
                            } else {
                                current
                            }
                        }
                    }
                    val taskToRun = claimedTask
                    if (taskToRun != null) {
                        launchDownload(taskToRun, claimedAttemptId)
                        slots--
                    }
                }
            }
        }
    }

    /**
     * 队列自愈：调度完全靠事件驱动（入队、任务结束、暂停继续），一旦登记表里留下死条目或漏掉
     * 一次唤醒，排队中的任务就永远停在 PENDING。这里每 [QUEUE_WATCHDOG_INTERVAL_MS] 做一次一致性
     * 检查，不动任何正在跑的下载：
     * 1. 清掉「协程已结束」的登记（正常收尾不会留下，残留只会来自取消与启动的竞态）；
     * 2. 卡在 DOWNLOADING 但协程已结束的任务回到 PENDING，按断点续传重新排队；
     * 3. 标记为 DOWNLOADING 却没有任何协程在跑的任务（例如入队时复用了旧的下载中记录）回到 PENDING；
     * 4. 有排队任务且有空位就补一次调度。
     */
    private suspend fun reconcileQueue() {
        val completedJobs = jobs.value.filterValues { it.isCompleted }
        if (completedJobs.isNotEmpty()) {
            val revived = mutableListOf<String>()
            completedJobs.forEach { (taskId, _) ->
                val task = store.tasks.value[taskId]
                if (task != null && task.status == DownloadStatus.DOWNLOADING && store.belongsToCurrent(task)) {
                    // 协程已结束而任务还挂在「下载中」：恢复成排队，按已落盘区间续传
                    store.updateTask(taskId) { it.copy(status = DownloadStatus.PENDING, speedBytesPerSec = 0L, segments = null) }
                    revived += taskId
                }
            }
            jobs.update { it - completedJobs.keys }
            PikoLog.w(DOWNLOAD_LOG_TAG, "队列自愈：清理 ${completedJobs.size} 个已结束的下载登记" +
                if (revived.isEmpty()) "" else "，${revived.size} 个卡在下载中的任务重新排队")
        }
        // 没有协程在跑的「下载中」任务永远不会再被调度：入队时如果复用了表里旧的下载中记录，
        // 就会留下这种孤儿。把它放回排队，让 pumpQueue 重新认领（调度与登记都在 queueLock 内，不会误伤）。
        var orphans = 0
        queueLock.withLock {
            val orphaned = store.tasks.value.values.filter {
                it.status == DownloadStatus.DOWNLOADING && !isJobActive(it.taskId) && store.belongsToCurrent(it)
            }
            if (orphaned.isNotEmpty()) {
                store.updateTasks { tasks ->
                    tasks + orphaned.mapNotNull { task ->
                        tasks[task.taskId]?.takeIf { it.status == DownloadStatus.DOWNLOADING }?.let {
                            task.taskId to it.copy(status = DownloadStatus.PENDING, speedBytesPerSec = 0L, segments = null)
                        }
                    }
                }
                orphans = orphaned.size
            }
        }
        if (orphans > 0) PikoLog.w(DOWNLOAD_LOG_TAG, "队列自愈：$orphans 个没有协程的下载中任务重新排队")
        val pending = store.tasks.value.values.count { it.status == DownloadStatus.PENDING && store.belongsToCurrent(it) }
        if (pending > 0 && jobs.value.values.count { it.isActive } < maxParallel) pumpQueue()
    }

    private suspend fun rebalanceConcurrency(limit: Int) {
        val toRequeue = queueLock.withLock {
            val activeIds = jobs.value.filterValues { it.isActive }.keys
            val excess = activeIds.size - limit
            if (excess <= 0) return@withLock emptyList()
            val candidates = store.tasks.value.values
                .filter { it.taskId in activeIds && it.status == DownloadStatus.DOWNLOADING && !it.converting && !it.isSegment }
                .sortedByDescending { it.createdAtMs }
                .take(excess)
                .map { it.taskId }
            if (candidates.isNotEmpty()) {
                withPikoLock(attemptLock) {
                    // 退回排队的任务换一个代际号，旧协程随后被取消，收尾时不能再写回状态
                    for (id in candidates) {
                        activeAttempts[id] = ++nextAttemptId
                    }
                    store.updateTasks { tasks ->
                        tasks + candidates.mapNotNull { id ->
                            tasks[id]?.takeIf { it.status == DownloadStatus.DOWNLOADING }?.let {
                                id to it.copy(status = DownloadStatus.PENDING, speedBytesPerSec = 0L)
                            }
                        }
                    }
                }
            }
            candidates
        }
        if (toRequeue.isNotEmpty()) {
            toRequeue.forEach { jobs.value[it]?.cancel() }
        } else {
            pumpQueue()
        }
    }

    fun startDownload(taskId: String) {
        val shouldPump = withPikoLock(attemptLock) {
            val task = store.tasks.value[taskId] ?: return
            if (isJobActive(taskId)) return
            activeAttempts[taskId] = ++nextAttemptId
            if (!store.belongsToCurrent(task)) {
                store.updateTask(taskId) { it.copy(status = DownloadStatus.PAUSED, errorMessage = null) }
                false
            } else {
                store.updateTask(taskId) { it.copy(status = DownloadStatus.PENDING, errorMessage = null) }
                true
            }
        }
        if (shouldPump) pumpQueue()
    }

    fun pauseBatchInternal(batchId: String, log: Boolean) {
        val ids = store.batchTaskIds(batchId)
        val batch = ids.firstNotNullOfOrNull { store.tasks.value[it]?.batch }
        var pausedCount = 0
        var pausedJobs = emptyList<Job>()
        store.clearInterruptedTasks(ids.toSet())
        withPikoLock(attemptLock) {
            store.updateTasks { tasks ->
                pausedCount = 0
                tasks + ids.mapNotNull { id ->
                    tasks[id]?.takeIf { it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING }
                        ?.let {
                            pausedCount++
                            // 换代际号：取消中的旧协程收尾时不得把 PAUSED 覆盖成别的状态
                            activeAttempts[id] = ++nextAttemptId
                            id to it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                        }
                }
            }
            pausedJobs = ids.mapNotNull { jobs.value[it] }
        }
        pausedJobs.forEach { it.cancel() }
        if (log && pausedCount > 0) {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Paused download batch: batch=$batchId, ${logFolder(batch?.sourceFolderId)}, paused=$pausedCount")
        }
        pumpQueue()
    }

    fun resumeBatch(batchId: String) {
        val ids = store.batchTaskIds(batchId)
        val batch = ids.firstNotNullOfOrNull { store.tasks.value[it]?.batch }
        var resumedCount = 0
        withPikoLock(attemptLock) {
            store.updateTasks { tasks ->
                resumedCount = 0
                tasks + ids.mapNotNull { id ->
                    tasks[id]?.takeIf { (it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED) && store.belongsToCurrent(it) }
                        ?.let {
                            resumedCount++
                            activeAttempts[id] = ++nextAttemptId
                            id to it.copy(status = DownloadStatus.PENDING, errorMessage = null)
                        }
                }
            }
        }
        if (resumedCount > 0) {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Resumed download batch: batch=$batchId, ${logFolder(batch?.sourceFolderId)}, resumed=$resumedCount")
        }
        pumpQueue()
    }

    fun cancelBatch(batchId: String) {
        store.dismissListing(batchId)
        val tasks = store.tasks.value.values.filter { it.batch?.id == batchId }
        val batch = tasks.firstOrNull()?.batch ?: return
        val folder = batch.folderName
        PikoLog.i(
            DOWNLOAD_LOG_TAG,
            "Cancelling download batch: batch=$batchId, ${logFolder(batch.sourceFolderId)}, " +
                "tasks=${tasks.size}, completed=${tasks.count { it.status == DownloadStatus.COMPLETED }}, deleteLocal=true",
        )
        pauseBatchInternal(batchId, log = false)
        val removals = tasks.mapNotNull { cancelDownloadInternal(it.taskId, log = false) }
        scope.launch(Dispatchers.IO) {
            removals.joinAll()
            if (batch.isFolder) {
                runSuspendCatching { store.storageFor(batch).pruneEmptyFolders(folder) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to prune empty folders after cancelling batch=$batchId (${logFolder(batch.sourceFolderId)})")
            }
        }
    }

    fun pauseDownloadInternal(taskId: String, log: Boolean) {
        store.clearInterruptedTask(taskId)
        val current = store.tasks.value[taskId]
        if (log && current != null && (current.status == DownloadStatus.PENDING || current.status == DownloadStatus.DOWNLOADING)) {
            val progressDetail = when {
                current.isSegment -> "range=${current.startMs}..${current.endMs}ms, progress=${((current.progressFraction ?: 0f) * 100).toInt()}%"
                current.converting -> "stage=remux, progress=${((current.progressFraction ?: 0f) * 100).toInt()}%"
                else -> "bytes=${current.downloadedBytes}/${current.totalBytes}"
            }
            PikoLog.d(DOWNLOAD_LOG_TAG, "Paused download: task=${logDownloadTask(taskId)}, ${logFile(current.fileId, current.fileName)}, $progressDetail")
        }
        val pausedJob = withPikoLock(attemptLock) {
            store.updateTask(taskId) {
                if (it.status == DownloadStatus.PENDING || it.status == DownloadStatus.DOWNLOADING) {
                    activeAttempts[taskId] = ++nextAttemptId
                    it.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                } else {
                    it
                }
            }
            jobs.value[taskId]
        }
        pausedJob?.cancel()
        pumpQueue()
    }

    fun pauseAll() {
        store.clearAllInterruptedTasks()
        val ids = ArrayList<String>()
        val pausedJobs = withPikoLock(attemptLock) {
            store.updateTasks { tasks ->
                ids.clear()
                tasks + tasks.values.mapNotNull { task ->
                    if (task.status == DownloadStatus.PENDING || task.status == DownloadStatus.DOWNLOADING) {
                        ids += task.taskId
                        activeAttempts[task.taskId] = ++nextAttemptId
                        task.taskId to task.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L)
                    } else {
                        null
                    }
                }
            }
            ids.mapNotNull { jobs.value[it] }
        }
        if (ids.isNotEmpty()) PikoLog.i(DOWNLOAD_LOG_TAG, "Paused all active downloads: count=${ids.size}")
        pausedJobs.forEach { it.cancel() }
        pumpQueue()
    }

    /**
     * 只删任务记录，不删已下载的文件、也不丢弃稀疏缓存（与「取消下载」区分）。
     * 供下载页「删除记录」使用。
     */
    fun removeTaskRecords(taskIds: Collection<String>): List<String> {
        val existing = taskIds.distinct().filter { store.tasks.value.containsKey(it) }
        if (existing.isEmpty()) return emptyList()
        existing.forEach { id ->
            jobs.value[id]?.cancel()
            store.removeTask(id)
            store.clearInterruptedTask(id)
        }
        scope.launch { store.flushPersistence() }
        PikoLog.i(DOWNLOAD_LOG_TAG, "删除任务记录：${existing.size} 个，磁盘文件保留")
        return existing
    }

    fun cancelDownloadInternal(taskId: String, log: Boolean): Job? {
        store.clearInterruptedTask(taskId)
        val job: Job?
        val task: DownloadTask?
        withPikoLock(attemptLock) {
            activeAttempts.remove(taskId)
            job = jobs.value[taskId]
            task = store.removeTask(taskId)
        }
        job?.cancel()
        if (task == null) {
            pumpQueue()
            return null
        }
        pumpQueue()
        if (log) {
            PikoLog.d(DOWNLOAD_LOG_TAG, "Cancelled download: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, status=${task.status}")
        }
        return scope.launch(Dispatchers.IO) {
            suspend fun discardCache() {
                runSuspendCatching { fileCachePool.discard(task.account, task.gcid, task.cacheSize, task.taskId, task.cacheMediaId) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to discard sparse cache for cancelled task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
            }
            if (task.sparseCache) {
                discardCache()
            }
            runSuspendCatching { job?.cancelAndJoin() }
                .logFailure(DOWNLOAD_LOG_TAG, "Error while awaiting cancelled download job: task=${logDownloadTask(taskId)}")
            runSuspendCatching { fileCachePool.discardByOwner(taskId) }
                .logFailure(DOWNLOAD_LOG_TAG, "Failed to release owner cache pins for cancelled task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
            if (task.sparseCache || !task.isSegment) {
                discardCache()
            }
            if (task.status == DownloadStatus.COMPLETED && task.destinationPath.isNotBlank()) {
                runSuspendCatching {
                    store.storageFor(task).delete(task.destinationPath)
                }.logFailure(DOWNLOAD_LOG_TAG, "Failed to delete local target for cancelled task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
            }
        }
    }

    private fun launchDownload(task: DownloadTask, attemptId: Long) {
        val taskId = task.taskId
        if (!store.belongsToCurrent(task)) {
            updateTaskForAttempt(taskId, attemptId) { it.copy(status = DownloadStatus.PAUSED, errorMessage = null) }
            return
        }
        if (task.isSegment) {
            PikoLog.d(DOWNLOAD_LOG_TAG, "Starting segment extraction: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, range=${task.startMs}..${task.endMs}ms")
        }
        if (task.isSegment) startSegment(task, attemptId) else launchTracked(taskId, attemptId) { runDownload(task, attemptId) }
    }

    private suspend fun runDownload(queued: DownloadTask, attemptId: Long) {
        var task = queued
        val taskId = task.taskId
        val client = clientProvider.currentClient.value ?: run {
            PikoLog.w(DOWNLOAD_LOG_TAG, "Download failed: not signed in (task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)})")
            updateTaskForAttempt(taskId, attemptId) {
                it.copy(status = DownloadStatus.FAILED, errorMessage = tr("未登录", "Not signed in", "ログインしていません", "로그인하지 않았습니다", "尚未登入"))
            }
            return
        }
        var lease: PikoFileCachePool.Lease? = null
        val started = TimeSource.Monotonic.markNow()
        try {
            if (task.qualityCap > 0 || task.quality != null) task = chooseQuality(task, attemptId)
            // 原画整文件的普通下载交给注入的分段实现：它直接写下载目录里的目标文件，
            // 与下面的 SDK 稀疏暂存是二选一，不会出现两套逻辑同时写同一个文件。
            val direct = directDownloader
            if (direct != null && !task.isSegment && task.mediaId == null && task.totalBytes > 0) {
                runDirectDownload(task, direct, attemptId)
                return
            }
            val isLeased = task.leasedSource || LeasedFile.isLeased(task.fileId)
            val leaseParentId = if (isLeased) {
                runSuspendCatching { mediaRepository?.leaseFolder?.invoke(client) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to resolve lease folder for task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
                    .getOrNull()
                    ?: task.parentId.takeIf { isDriveFolderId(it) }.orEmpty()
            } else {
                task.parentId
            }
            // 「单文件连接数」设置（1–8）落到每个文件自己的连接预算上：它只决定一个文件
            // 同时开几条 Range 连接，不决定能同时下几个任务（那是 maxConcurrentDownloads）。
            // 账号总量由 SDK 统一封顶（16 条，与播放/缩略图共用）。
            val perFileConnections = preferences.concurrentConnectionsFlow.firstOrNull()
                ?.coerceIn(DownloadConcurrencyDefaults.MIN, DownloadConcurrencyDefaults.MAX)
                ?: client.connectionBudget
            lease = fileCachePool.acquire(
                client = client,
                fileId = task.fileId,
                gcid = task.gcid,
                size = if (task.mediaId != null) task.fullFileSize else task.totalBytes,
                name = task.fileName,
                parentId = leaseParentId,
                leased = isLeased,
                retained = true,
                concurrency = perFileConnections,
                owner = taskId,
                mediaId = task.mediaId,
                streamSize = task.totalBytes,
            )
            val entry = lease.entry
            val importLegacyPrefix = !task.sparseCache && task.mediaId == null && task.downloadedBytes > 0L
            task = task.copy(
                account = client.account,
                sparseCache = true,
                downloadedBytes = entry.store.heldBytes.value,
                status = DownloadStatus.DOWNLOADING,
                errorMessage = null,
            )
            val published = updateTaskForAttempt(taskId, attemptId) {
                it.copy(
                    account = client.account,
                    sparseCache = true,
                    downloadedBytes = entry.store.heldBytes.value,
                    status = DownloadStatus.DOWNLOADING,
                    errorMessage = null,
                )
            }
            if (!published) throw CancellationException("Download attempt superseded")
            val taskStorage = store.storageFor(task)
            if (importLegacyPrefix) {
                val legacyPath = taskStorage.locate(task.fileName)?.takeUnless { it.startsWith("content:") }
                    ?: if (taskStorage.existingLength(task.fileName) > 0L) taskStorage.downloadTarget(task.fileName) else null
                if (legacyPath != null) entry.store.importPrefix(legacyPath)
            }
            val heldAtStart = entry.store.heldBytes.value
            val logEach = task.batch == null || task.totalBytes >= BATCH_LOG_MIN_BYTES
            if (logEach) {
                PikoLog.d(
                    DOWNLOAD_LOG_TAG,
                    "Download started: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, held=$heldAtStart/${task.totalBytes} B" +
                        (if (isLeased) ", leased=true" else "") +
                        (limiter.bytesPerSecond?.let { ", limit=${it / 1024} KiB/s" } ?: ""),
                )
            }
            coroutineScope {
                val networkStarted = TimeSource.Monotonic.markNow()
                val missingAll = entry.store.missing(entry.handle.contentKey, downloadOrder(task.totalBytes))
                val download = entry.cache.download(missingAll, StreamRole.BACKGROUND)
                val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                    if (it != null) download.cancel()
                }
                try {
                    download.await()
                } finally {
                    cancelHandle?.dispose()
                    download.cancel()
                }
                val networkMs = networkStarted.elapsedNow().inWholeMilliseconds
                check(entry.store.heldBytes.value == task.totalBytes) {
                    "Sparse cache still has missing blocks (${entry.store.heldBytes.value}/${task.totalBytes} B)"
                }
                val exportStarted = TimeSource.Monotonic.markNow()
                entry.store.flush()
                val target = taskStorage.downloadTarget(task.fileName)
                if (task.mediaId == null) entry.store.exportTo(target) else convertTranscode(task, entry.store, target, attemptId)
                val destination = taskStorage.commit(task.fileName, target)
                val exportMs = exportStarted.elapsedNow().inWholeMilliseconds
                val savedBytes = if (task.mediaId == null) task.totalBytes else taskStorage.existingLength(task.fileName)
                // 先发布完成状态再释放缓存租约：否则被取代的旧尝试可能把「已完成」覆盖掉
                val completedPublished = updateTaskForAttempt(taskId, attemptId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        totalBytes = savedBytes,
                        downloadedBytes = savedBytes,
                        speedBytesPerSec = 0L,
                        destinationPath = destination,
                        sparseCache = false,
                        converting = false,
                        progressFraction = null,
                    )
                }
                if (!completedPublished) throw CancellationException("Download attempt superseded")
                fileCachePool.complete(lease, taskId)
                val totalMs = started.elapsedNow().inWholeMilliseconds
                val fetchedBytes = (task.totalBytes - heldAtStart).coerceAtLeast(0L)
                val netRateSummary = if (fetchedBytes > 0L) "${fetchedBytes * 1000L / networkMs.coerceAtLeast(1L) / 1024L} KiB/s" else "cached"
                if (logEach) {
                    PikoLog.i(
                        DOWNLOAD_LOG_TAG,
                        "Download completed: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                            "streamBytes=${task.totalBytes}, fetchedBytes=$fetchedBytes, networkMs=$networkMs ($netRateSummary), " +
                            "exportMs=$exportMs, totalMs=$totalMs" +
                            (task.quality?.let { ", remuxedQuality=$it, savedBytes=$savedBytes" } ?: ""),
                    )
                }
                clearRetryState(taskId)
                task.batch?.let { batch ->
                    val members = store.tasks.value.values.filter { it.batch?.id == batch.id }
                    if (members.all { it.status == DownloadStatus.COMPLETED }) {
                        PikoLog.i(
                            DOWNLOAD_LOG_TAG,
                            "Download batch completed: batch=${batch.id}, ${logFolder(batch.sourceFolderId)}, " +
                                "files=${members.size}, totalBytes=${members.sumOf { it.totalBytes }}",
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            clearRetryState(taskId)
            beforeCancellationPublish?.let { hook ->
                withContext(NonCancellable) { hook(taskId, attemptId) }
            }
            val held = lease?.entry?.store?.heldBytes?.value
            val updatedByAttempt = updateTaskForAttempt(taskId, attemptId) {
                it.copy(
                    status = if (it.status == DownloadStatus.PENDING) it.status else DownloadStatus.PAUSED,
                    downloadedBytes = held ?: it.downloadedBytes,
                    speedBytesPerSec = 0L,
                    converting = false,
                    progressFraction = null,
                )
            }
            if (!updatedByAttempt && held != null) {
                // 已被新一轮取代：只补一下已落盘字节，不碰状态
                withPikoLock(attemptLock) {
                    store.updateTask(taskId) {
                        if (it.status == DownloadStatus.PAUSED && held > it.downloadedBytes) it.copy(downloadedBytes = held) else it
                    }
                }
            }
            throw e
        } catch (e: Throwable) {
            if (isAttemptCurrent(taskId, attemptId)) {
                val stillCurrent = store.tasks.value[taskId]?.let(store::belongsToCurrent) ?: store.belongsToCurrent(task)
                if (!stillCurrent) {
                    PikoLog.i(
                        DOWNLOAD_LOG_TAG,
                        "Download paused after account switch: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                            "held=${lease?.entry?.store?.heldBytes?.value ?: task.downloadedBytes}/${task.totalBytes} B (${e::class.simpleName})",
                    )
                    updateTaskForAttempt(taskId, attemptId) {
                        it.copy(
                            status = DownloadStatus.PAUSED,
                            speedBytesPerSec = 0L,
                            downloadedBytes = lease?.entry?.store?.heldBytes?.value ?: it.downloadedBytes,
                            errorMessage = null,
                            converting = false,
                            progressFraction = null,
                        )
                    }
                } else {
                    val converting = store.tasks.value[taskId]?.converting == true
                    val heldBytes = lease?.entry?.store?.heldBytes?.value ?: task.downloadedBytes
                    val stage = if (lease == null) "before_cache_lease" else if (converting) "remux" else "transfer"
                    // 冷归档唤醒、BodyStall、直链过期、429/5xx 都是可恢复的：回到排队等下一轮，
                    // 而不是把「云端正在唤醒」这种临时状态显示成失败。
                    val retry = if (!converting && PikoErrorMapper.isRetryableDownloadFailure(e)) {
                        scheduleAutoRetry(taskId, attemptId, e)
                    } else {
                        null
                    }
                    if (retry != null) {
                        PikoLog.w(
                            DOWNLOAD_LOG_TAG,
                            "Download recoverable failure, will retry ${retry.attempt}/$MAX_DOWNLOAD_RETRIES " +
                                "in ${retry.waitMs}ms: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                                "held=$heldBytes/${task.totalBytes} B, elapsedMs=${started.elapsedNow().inWholeMilliseconds}, " +
                                "stage=$stage, reactivating=${retry.reactivating}",
                            e,
                        )
                        updateTaskForAttempt(taskId, attemptId) {
                            it.copy(
                                downloadedBytes = heldBytes,
                                converting = false,
                                progressFraction = null,
                            )
                        }
                    } else {
                        clearRetryState(taskId)
                        PikoLog.w(
                            DOWNLOAD_LOG_TAG,
                            "Download failed: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                                "held=$heldBytes/${task.totalBytes} B, " +
                                "elapsedMs=${started.elapsedNow().inWholeMilliseconds}, stage=$stage",
                            e,
                        )
                        updateTaskForAttempt(taskId, attemptId) {
                            it.copy(
                                status = DownloadStatus.FAILED,
                                speedBytesPerSec = 0L,
                                downloadedBytes = heldBytes,
                                // 失败行要能看出原因（HTTP 状态 / 直链失效 / 空间不足 / 目录不可写），原始堆栈只进日志
                                errorMessage = PikoErrorMapper.download(e),
                                converting = false,
                                progressFraction = null,
                            )
                        }
                    }
                }
            }
        } finally {
            val currentLease = lease
            if (currentLease != null) {
                val shouldPersistProgress = store.tasks.value[taskId] != null && currentLease.entry.retained
                currentLease.release()
                if (shouldPersistProgress && currentLease.entry.retained) {
                    withContext(NonCancellable) {
                        runCatching { currentLease.entry.store.flush() }
                            .logFailure(DOWNLOAD_LOG_TAG, "Failed to flush sparse cache bitmap on exit: task=${logDownloadTask(taskId)}, ${logFile(task.fileId, task.fileName)}")
                    }
                }
            }
        }
    }

    /**
     * 原画整文件走注入的分段实现。起点之后（[DownloadedSpan]）由它自己补齐，
     * 这里只负责把进度、续传点写回任务表，完成后提交并标记完成。
     *
     * 换过下载目录时旧的分段文件不在新目标路径下：此时丢掉续传记录从头下，
     * 宁可慢一点，也不能把「没校验过的字节」当成已下完。
     */
    private suspend fun runDirectDownload(task: DownloadTask, downloader: PikoDirectDownloader, attemptId: Long) {
        val taskId = task.taskId
        val taskStorage = store.storageFor(task)
        val target = taskStorage.downloadTarget(task.fileName)
        val resumable = task.completedRanges.takeIf { spans ->
            spans.isNotEmpty() && taskStorage.exists(task.fileName)
        }.orEmpty()
        if (task.completedRanges.isNotEmpty() && resumable.isEmpty()) {
            PikoLog.w(DOWNLOAD_LOG_TAG, "分段续传记录找不到对应文件（下载目录可能改过），从头下载：${logFile(task.fileId, task.fileName)}")
        }
        val startBytes = resumable.sumOf { it.length }
        if (!updateTaskForAttempt(taskId, attemptId) {
                it.copy(status = DownloadStatus.DOWNLOADING, segmented = true, errorMessage = null,
                    completedRanges = resumable, downloadedBytes = startBytes, speedBytesPerSec = 0L)
            }
        ) {
            throw CancellationException("Download attempt superseded")
        }
        PikoLog.i(DOWNLOAD_LOG_TAG, "分段下载开始：${logFile(task.fileId, task.fileName)}，${task.totalBytes} 字节，" +
            "已有 $startBytes 字节（${resumable.size} 段），落盘实现=${downloader.name}")
        val started = TimeSource.Monotonic.markNow()
        downloader.download(
            fileId = task.fileId,
            fileName = task.fileName,
            targetPath = target,
            totalBytes = task.totalBytes,
            completedRanges = resumable,
            onProgress = { progress ->
                updateTaskForAttempt(taskId, attemptId) { current ->
                    if (current.status == DownloadStatus.COMPLETED) current
                    else current.copy(downloadedBytes = progress.downloadedBytes, speedBytesPerSec = progress.speedBytesPerSec,
                        segments = progress.segments)
                }
            },
            onCheckpoint = { spans ->
                updateTaskForAttempt(taskId, attemptId) { current ->
                    if (current.status == DownloadStatus.COMPLETED) current else current.copy(completedRanges = spans)
                }
            },
        )
        val length = taskStorage.existingLength(task.fileName)
        check(length == task.totalBytes) { "分段下载结束但文件长度是 $length，应为 ${task.totalBytes}" }
        val destination = taskStorage.commit(task.fileName, target)
        val elapsed = started.elapsedNow().inWholeMilliseconds.coerceAtLeast(1)
        PikoLog.i(DOWNLOAD_LOG_TAG, "分段下载完成：${logFile(task.fileId, task.fileName)}，${task.totalBytes} 字节，" +
            "本次 ${task.totalBytes - startBytes} 字节，历时 $elapsed ms（平均 ${(task.totalBytes - startBytes) * 1000 / elapsed / 1024} KiB/s）")
        updateTaskForAttempt(taskId, attemptId) {
            it.copy(status = DownloadStatus.COMPLETED, downloadedBytes = it.totalBytes, speedBytesPerSec = 0L,
                destinationPath = destination, sparseCache = false, segments = null)
        }
    }

    private suspend fun chooseQuality(task: DownloadTask, attemptId: Long): DownloadTask {
        val repo = mediaRepository
        if (repo == null) {
            if (task.quality != null && (task.mediaId == null || task.totalBytes <= 0L)) error(TRANSCODE_GONE_MESSAGE)
            val fallback = task.copy(qualityCap = 0)
            if (task.qualityCap != 0) updateTaskForAttempt(task.taskId, attemptId) { it.copy(qualityCap = 0) }
            PikoLog.d(DOWNLOAD_LOG_TAG, "Media repository unavailable; using existing target for task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}")
            return fallback
        }
        val variant = repo.downloadVariant(task.fileId, task.quality, task.qualityCap).getOrThrow()
        var reVerifiedSameTarget = false
        val chosen = when {
            variant != null && variant.sizeBytes != null && variant.sizeBytes > 0 -> {
                reVerifiedSameTarget = task.quality != null && task.mediaId == variant.mediaId && task.totalBytes == variant.sizeBytes
                val name = if (task.quality == null) store.renamedForQuality(task, variant.name ?: ORIGINAL_QUALITY) else task.fileName
                task.copy(
                    qualityCap = 0,
                    quality = variant.name,
                    mediaId = variant.mediaId,
                    totalBytes = variant.sizeBytes,
                    downloadedBytes = if (reVerifiedSameTarget) task.downloadedBytes else 0L,
                    endMs = variant.durationMs,
                    fileName = name,
                    destinationPath = name,
                )
            }
            task.quality != null -> error(TRANSCODE_GONE_MESSAGE)
            else -> task.copy(qualityCap = 0)
        }
        val detail = "task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, chosen.fileName)}, " +
            "quality=${chosen.quality ?: "original"}${if (task.qualityCap > 0) " (cap=${task.qualityCap}p)" else ""}, streamBytes=${chosen.totalBytes}"
        if (reVerifiedSameTarget) {
            PikoLog.d(DOWNLOAD_LOG_TAG, "Verified transcode target: $detail")
        } else {
            PikoLog.i(DOWNLOAD_LOG_TAG, "Selected download quality: $detail")
        }
        updateTaskForAttempt(task.taskId, attemptId) {
            it.copy(
                qualityCap = chosen.qualityCap,
                quality = chosen.quality,
                mediaId = chosen.mediaId,
                totalBytes = chosen.totalBytes,
                downloadedBytes = chosen.downloadedBytes,
                endMs = chosen.endMs,
                fileName = chosen.fileName,
                destinationPath = chosen.destinationPath,
            )
        }
        return chosen
    }

    private suspend fun chooseSegmentQuality(task: DownloadTask, attemptId: Long): DownloadTask {
        val repo = mediaRepository
        if (repo == null) {
            if (task.quality != null && task.mediaId == null) error(TRANSCODE_GONE_MESSAGE)
            val fallback = task.copy(qualityCap = 0)
            if (task.qualityCap != 0) updateTaskForAttempt(task.taskId, attemptId) { it.copy(qualityCap = 0) }
            return fallback
        }
        val variant = repo.downloadVariant(task.fileId, task.quality, task.qualityCap).getOrThrow()
        if (variant == null && task.quality != null) error(TRANSCODE_GONE_MESSAGE)
        PikoLog.i(
            DOWNLOAD_LOG_TAG,
            "Selected segment quality: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                "quality=${variant?.name ?: "original"}${if (task.qualityCap > 0) " (cap=${task.qualityCap}p)" else ""}",
        )
        updateTaskForAttempt(task.taskId, attemptId) { it.copy(qualityCap = 0, quality = variant?.name, mediaId = variant?.mediaId) }
        return task.copy(qualityCap = 0, quality = variant?.name, mediaId = variant?.mediaId)
    }

    private suspend fun convertTranscode(task: DownloadTask, fileStore: PersistentFileStore, target: String, attemptId: Long) {
        val converter = segmentDownloader ?: error(
            tr(
                "当前平台不支持转封装",
                "Remuxing is not supported on this platform",
                "このプラットフォームでは再多重化に対応していません",
                "이 플랫폼에서는 리먹싱을 지원하지 않습니다",
                "目前平台不支援轉封裝",
            ),
        )
        updateTaskForAttempt(task.taskId, attemptId) { it.copy(converting = true, progressFraction = 0f, speedBytesPerSec = 0L) }
        val started = TimeSource.Monotonic.markNow()
        val logicalOpen = fileStore.logicalSourceFactory()?.let { open -> suspend { open() } }
        converter.remux(
            PikoRemuxRequest(
                sourcePath = fileStore.path,
                destinationPath = target,
                durationMillis = task.endMs,
                openRandomAccess = logicalOpen,
            ),
        ) { fraction ->
            updateTaskForAttempt(task.taskId, attemptId) { it.copy(progressFraction = fraction) }
        }.getOrThrow()
        PikoLog.d(DOWNLOAD_LOG_TAG, "Remuxed transcode stream to MP4: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, elapsedMs=${started.elapsedNow().inWholeMilliseconds}")
    }

    private fun downloadOrder(size: Long): List<LongRange> =
        if (size > 0L) listOf(0L until size) else emptyList()

    private fun startSegment(task: DownloadTask, attemptId: Long) {
        val extractor = segmentDownloader ?: run {
            PikoLog.w(DOWNLOAD_LOG_TAG, "Segment extraction failed: platform extractor unavailable (task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)})")
            updateTaskForAttempt(task.taskId, attemptId) {
                it.copy(
                    status = DownloadStatus.FAILED,
                    errorMessage = tr(
                        "当前平台不支持片段截取",
                        "Clip extraction is not supported on this platform",
                        "このプラットフォームでは区間切り出しに対応していません",
                        "이 플랫폼에서는 구간 추출을 지원하지 않습니다",
                        "目前平台不支援片段擷取",
                    ),
                )
            }
            return
        }
        launchTracked(task.taskId, attemptId) {
            val repo = mediaRepository
            if (!updateTaskForAttempt(task.taskId, attemptId) {
                    it.copy(status = DownloadStatus.DOWNLOADING, progressFraction = 0f, errorMessage = null)
                }
            ) {
                return@launchTracked
            }
            val chosen = try {
                if (task.qualityCap > 0 || task.quality != null) chooseSegmentQuality(task, attemptId) else task
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                PikoLog.w(DOWNLOAD_LOG_TAG, "Failed to select segment quality: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}", e)
                updateTaskForAttempt(task.taskId, attemptId) { it.copy(status = DownloadStatus.FAILED, errorMessage = e.message) }
                return@launchTracked
            }
            updateTaskForAttempt(task.taskId, attemptId) { it.copy(sparseCache = it.sparseCache || repo != null) }
            var cacheSize = chosen.fullFileSize
            val started = TimeSource.Monotonic.markNow()
            extractor.extract(
                PikoSegmentRequest(
                    sourceUrl = task.streamUrl.orEmpty(),
                    destinationPath = task.destinationPath,
                    fileName = task.fileName,
                    startMillis = task.startMs,
                    endMillis = task.endMs,
                    openRandomAccess = repo?.let {
                        {
                            it.openRandomAccess(task.fileId, retainedBy = task.taskId, mediaId = chosen.mediaId).getOrThrow().also { source ->
                                if (chosen.mediaId != null && source.size != cacheSize) {
                                    cacheSize = source.size
                                    updateTaskForAttempt(task.taskId, attemptId) { current -> current.copy(fullFileSize = source.size) }
                                }
                            }
                        }
                    },
                ),
            ) { fraction ->
                updateTaskForAttempt(task.taskId, attemptId) { it.copy(progressFraction = fraction) }
            }.onSuccess { path ->
                val size = runSuspendCatching { store.storageFor(task).existingLength(task.fileName) }
                    .logFailure(DOWNLOAD_LOG_TAG, "Failed to read extracted segment size: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}")
                    .getOrDefault(0L)
                val published = updateTaskForAttempt(task.taskId, attemptId) {
                    it.copy(
                        status = DownloadStatus.COMPLETED,
                        destinationPath = path,
                        progressFraction = 1f,
                        totalBytes = size,
                        downloadedBytes = size,
                        sparseCache = false,
                    )
                }
                if (published) {
                    PikoLog.i(
                        DOWNLOAD_LOG_TAG,
                        "Segment extraction completed: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                            "range=${task.startMs}..${task.endMs}ms, quality=${chosen.quality ?: "original"}, savedBytes=$size, elapsedMs=${started.elapsedNow().inWholeMilliseconds}",
                    )
                    if (repo != null) {
                        fileCachePool.discard(task.account, task.gcid, cacheSize, task.taskId, chosen.mediaId)
                        fileCachePool.discardByOwner(task.taskId)
                    }
                }
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (isAttemptCurrent(task.taskId, attemptId)) {
                    PikoLog.w(
                        DOWNLOAD_LOG_TAG,
                        "Segment extraction failed: task=${logDownloadTask(task.taskId)}, ${logFile(task.fileId, task.fileName)}, " +
                            "range=${task.startMs}..${task.endMs}ms, elapsedMs=${started.elapsedNow().inWholeMilliseconds}",
                        error,
                    )
                    updateTaskForAttempt(task.taskId, attemptId) { it.copy(status = DownloadStatus.FAILED, errorMessage = error.message) }
                }
            }
        }
    }

    private fun launchTracked(taskId: String, attemptId: Long, block: suspend () -> Unit) {
        var previous: Job? = null
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val self = currentCoroutineContext()[Job]
            try {
                previous?.join()
                if (!isAttemptCurrent(taskId, attemptId)) return@launch
                if (store.tasks.value[taskId]?.status != DownloadStatus.DOWNLOADING) return@launch
                block()
            } finally {
                jobs.update { current -> if (current[taskId] === self) current - taskId else current }
                pumpQueue()
            }
        }
        val registered = withPikoLock(attemptLock) {
            if (activeAttempts[taskId] != attemptId) {
                false
            } else {
                var ok = false
                jobs.update { current ->
                    val existing = current[taskId]
                    if (existing?.isActive == true) {
                        ok = false
                        current
                    } else {
                        ok = true
                        previous = existing
                        current + (taskId to job)
                    }
                }
                ok
            }
        }
        if (registered) job.start() else job.cancel()
    }

    companion object {
        private val listingLeftAccountMessage: String
            get() = tr("切换账号时中断", "Interrupted by account switch", "アカウント切り替えにより中断されました", "계정 전환으로 중단됨", "切換帳號時中斷")
        private const val PROGRESS_INTERVAL_MS = 500L
        private const val PLAYBACK_WAKE_GRACE_TICKS = 10
        private const val LOG_INTERVAL_MS = 10_000L
        private const val SPEED_WINDOW_MS = 3_000L
        private const val BATCH_PARALLEL = 3
        private const val BATCH_LOG_MIN_BYTES = 64L * 1024 * 1024
        /** 队列自愈的检查间隔；30s 足够兜住漏唤醒，又不会频繁扫描任务表。 */
        private const val QUEUE_WATCHDOG_INTERVAL_MS = 30_000L
        /** 可恢复失败最多自动重试几轮；冷唤醒单轮由 SDK 先等 5 分钟，这里再补几轮。 */
        private const val MAX_DOWNLOAD_RETRIES = 8
        private const val RETRY_BASE_MS = 15_000L
        private const val RETRY_MAX_MS = 120_000L
        /** 冷归档唤醒给更长的退避：云端真正恢复可能要十几分钟。 */
        private const val RETRY_REACTIVATING_BASE_MS = 60_000L
        private const val RETRY_REACTIVATING_MAX_MS = 300_000L
    }
}
