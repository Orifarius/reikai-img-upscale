package reikai.reader.upscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The reader cancels upscales while holding its own page lock, and its listener takes that lock to
 * answer. So the enhancer may never call a listener while holding its queue lock.
 */
class ImageEnhancerLockTest {

    private val enhancer = idleEnhancer()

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
        val _ = enqueue(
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
            val _ = enqueue(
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
        val release = enhancer.holdWorker()
        val dropped = CountDownLatch(1)
        thread(isDaemon = true) {
            val _ = enqueue(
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

    private companion object {
        const val LOCK_WAIT_SECONDS = 2L
    }
}
