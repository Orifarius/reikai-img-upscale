package reikai.reader.upscale

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The reader cancels upscales while holding its own page lock, and its listener takes that lock to
 * answer. So the enhancer may never call a listener while holding its queue lock.
 */
class ImageEnhancerLockTest {

    // Live upscaling off: a job is polled and vetted, then ends without needing an NPU.
    private val preferences = mockk<ReaderPreferences> {
        every { upscaleEnabled } returns mockk { every { get() } returns false }
    }
    private val enhancer = ImageEnhancer(mockk(), mockk(), mockk(), preferences)

    @Test
    fun `evicting a page while the worker vets another does not deadlock`() {
        val pageLock = Any()
        val firstDone = CountDownLatch(1)
        val evicting = CountDownLatch(1)
        val vetting = CountDownLatch(1)
        val evicted = CountDownLatch(1)

        val first = enqueue("first", listener(onEnd = { firstDone.countDown() }))
        firstDone.awaitOrFail("the first job never ended")

        thread(isDaemon = true) {
            synchronized(pageLock) {
                evicting.countDown()
                vetting.await()
                first.cancel()
            }
            evicted.countDown()
        }
        evicting.awaitOrFail("the eviction never started")
        enqueue(
            "second",
            listener(
                wanted = {
                    vetting.countDown()
                    synchronized(pageLock) { true }
                },
            ),
        )

        evicted.awaitOrFail("the reader and the upscaler wait for each other's lock")
    }

    @Test
    fun `no listener callback runs under the queue lock`() {
        val calls = ConcurrentLinkedQueue<String>()
        val blocked = ConcurrentLinkedQueue<String>()
        fun probe(name: String) {
            calls += name
            val free = CountDownLatch(1)
            thread(isDaemon = true) {
                enhancer.cancelReaderJobs()
                free.countDown()
            }
            if (!free.await(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) blocked += name
        }

        fun run(name: String, wanted: Boolean) {
            val ended = CountDownLatch(1)
            enqueue(
                name,
                listener(
                    wanted = {
                        probe("$name: isStillWanted")
                        wanted
                    },
                    onEnd = {
                        probe("$name: end")
                        ended.countDown()
                    },
                ),
            )
            ended.awaitOrFail("$name never ended")
        }
        run("unwanted", wanted = false)
        run("unfinished", wanted = true)

        // A queued job dropped by cancelAll, with the worker held in another one.
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dropped = CountDownLatch(1)
        enqueue(
            "busy",
            listener(
                onEnd = {
                    busy.countDown()
                    release.await()
                },
            ),
        )
        busy.awaitOrFail("the worker never took the busy job")
        thread(isDaemon = true) {
            enqueue(
                "queued",
                listener(
                    onEnd = {
                        probe("queued: end")
                        dropped.countDown()
                    },
                ),
            )
            enhancer.cancelAll()
        }
        dropped.awaitOrFail("the queued job was never told it was cancelled")
        release.countDown()

        assertEquals(
            listOf(
                "unwanted: isStillWanted",
                "unwanted: end",
                "unfinished: isStillWanted",
                "unfinished: end",
                "queued: end",
            ),
            calls.distinct(),
        )
        assertTrue(blocked.isEmpty(), "called under the queue lock: $blocked")
    }

    private fun enqueue(key: String, listener: ImageEnhancer.Listener) =
        enhancer.enqueue(key, key, ImageEnhancer.Priority.PRELOAD_NEXT, { null }, listener)

    private fun CountDownLatch.awaitOrFail(message: String) =
        assertTrue(await(TIMEOUT_SECONDS, TimeUnit.SECONDS), message)

    private fun listener(wanted: () -> Boolean = { true }, onEnd: () -> Unit = {}) = object : ImageEnhancer.Listener {
        override fun isStillWanted() = wanted()
        override fun onCachedFileReady(file: File) = Unit
        override fun onProgressiveBandReady(
            rgbaBuffer: ByteBuffer,
            outWidth: Int,
            outHeight: Int,
            bandOutY0: Int,
            bandOutY1: Int,
            firstBand: Boolean,
        ) = Unit
        override fun onComplete(rgbaBuffer: ByteBuffer, outWidth: Int, outHeight: Int, wasProgressive: Boolean) = Unit
        override fun onSkippedOrFailed(reason: String) = onEnd()
    }

    private companion object {
        const val TIMEOUT_SECONDS = 10L
        const val LOCK_WAIT_SECONDS = 2L
    }
}
