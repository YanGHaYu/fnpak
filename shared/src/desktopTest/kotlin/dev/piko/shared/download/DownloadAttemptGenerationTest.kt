package dev.piko.shared.download

import dev.piko.download.DownloadStatus
import dev.piko.shared.media.testing.FakePikPakCloud
import dev.piko.shared.smoke.DirectoryStorage
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.FileStat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DownloadAttemptGenerationTest {
    private val blockSize = 256 * 1024

    @Test
    fun pauseThenImmediateResumeNeverLetsCancelledPredecessorOverwriteNewAttempt() = smoke { scope ->
        val payload = ByteArray(blockSize * 2) { ((it * 7 + 1) % 251).toByte() }
        val attempt1InCdn = CompletableDeferred<Unit>()
        val holdAttempt1Cdn = CompletableDeferred<Unit>()
        val allowSecondAttempt = AtomicBoolean(false)
        val cdnCalls = AtomicInteger(0)

        val cloud = FakePikPakCloud(
            origin = payload,
            beforeCdnRange = {
                val n = cdnCalls.incrementAndGet()
                if (!allowSecondAttempt.get()) {
                    if (n == 1) attempt1InCdn.complete(Unit)
                    holdAttempt1Cdn.await()
                }
            },
        )
        val root = Files.createTempDirectory("piko-attempt-gen").toFile()
        try {
            val coordinator = PikoDownloadCoordinator(
                clientProvider = cloud.provider,
                preferences = MemoryPreferences(),
                storage = DirectoryStorage(root),
                scope = scope,
            )

            val predecessorEnteredCatch = CompletableDeferred<Unit>()
            val releasePredecessor = CompletableDeferred<Unit>()
            val cancelledAttempts = AtomicInteger(0)
            coordinator.taskExecutor.beforeCancellationPublish = { taskId, _ ->
                if (taskId == "f1" && cancelledAttempts.incrementAndGet() == 1) {
                    predecessorEnteredCatch.complete(Unit)
                    releasePredecessor.await()
                }
            }

            coordinator.enqueue(FileStat(id = "f1", name = "movie.mkv", size = payload.size.toString(), hash = "GCIDGEN0001"))
            withTimeout(5_000) { attempt1InCdn.await() }
            awaitUntil("first attempt is downloading") {
                coordinator.tasks.value["f1"]?.status == DownloadStatus.DOWNLOADING
            }

            // 暂停第一次尝试；它会停在 catch(CancellationException) 发布 PAUSED 之前。
            coordinator.pauseDownload("f1")
            withTimeout(5_000) { predecessorEnteredCatch.await() }
            assertEquals(DownloadStatus.PAUSED, coordinator.tasks.value["f1"]?.status)

            // 记录立即继续之后的每一次状态变化，验证旧尝试不会把新尝试的状态覆盖回去。
            val statusesAfterResume = CopyOnWriteArrayList<DownloadStatus>()
            val resumeStarted = AtomicBoolean(false)
            val observer = scope.launch(Dispatchers.Default) {
                coordinator.tasks.collect { map ->
                    if (resumeStarted.get()) {
                        map["f1"]?.status?.let { statusesAfterResume.add(it) }
                    }
                }
            }

            allowSecondAttempt.set(true)
            resumeStarted.set(true)
            coordinator.startDownload("f1")

            // 旧尝试还卡在 catch(CancellationException) 里时，新尝试也必须已被认领为 DOWNLOADING。
            awaitUntil("second attempt claimed DOWNLOADING while predecessor is still exiting") {
                coordinator.tasks.value["f1"]?.status == DownloadStatus.DOWNLOADING &&
                    coordinator.taskExecutor.isJobActive("f1")
            }

            // 现在让旧尝试执行 CancellationException 的状态发布与 finally 清理。
            releasePredecessor.complete(Unit)

            awaitUntil("resumed attempt completes cleanly", 15_000) {
                coordinator.tasks.value["f1"]?.status == DownloadStatus.COMPLETED
            }
            observer.cancel()

            assertFalse(
                DownloadStatus.PAUSED in statusesAfterResume,
                "Cancelled predecessor must never overwrite resumed attempt status back to PAUSED: $statusesAfterResume",
            )
            assertContentEquals(payload, root.resolve("movie.mkv").readBytes())
        } finally {
            holdAttempt1Cdn.complete(Unit)
            root.deleteRecursively()
        }
    }
}
