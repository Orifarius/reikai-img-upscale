package reikai.reader.upscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

/**
 * Pages showing the same image (a split page's halves, a page asked for again on every turn) share one
 * job, and each still hears how it ended. The worker is held meanwhile, so the requests queue up.
 */
class ImageEnhancerSharingTest {

    private val enhancer = idleEnhancer()

    @Test
    fun `a second request for a queued image hears its outcome too`() {
        val release = enhancer.holdWorker()
        val ended = ConcurrentLinkedQueue<String>()
        val done = CountDownLatch(2)
        val first = request("page", listener(onEnd = { ended += "first"; done.countDown() }))
        val second = request("page", listener(onEnd = { ended += "second"; done.countDown() }))
        release.countDown()

        done.awaitOrFail("a request for the queued image never heard back: only $ended")
        assertEquals(setOf("first", "second"), ended.toSet())
        assertFalse(first.isActive || second.isActive, "a handle still waits for a job that ended")
    }

    @Test
    fun `letting go of one request keeps the job for the rest, and a later one joins it`() {
        val release = enhancer.holdWorker()
        val asked = ConcurrentLinkedQueue<String>()
        val ended = ConcurrentLinkedQueue<String>()
        val done = CountDownLatch(2)
        fun tracked(name: String, onEnd: () -> Unit = {}) = listener(
            wanted = {
                asked += name
                true
            },
            onEnd = {
                ended += name
                onEnd()
            },
        )
        val _ = request("page", tracked("first") { done.countDown() })
        request("page", tracked("second")).cancel()
        val _ = request("page", tracked("third") { done.countDown() })
        release.countDown()

        done.awaitOrFail("a request made after another was let go was lost: ended $ended")
        assertEquals(setOf("first", "third"), ended.toSet())
        assertTrue(asked.isNotEmpty() && "second" !in asked, "asked $asked")
    }

    @Test
    fun `a job no request wants any more is dropped unasked`() {
        val release = enhancer.holdWorker()
        val asked = ConcurrentLinkedQueue<String>()
        val first = request("page", listener(wanted = { asked += "first"; true }))
        val second = request("page", listener(wanted = { asked += "second"; true }))
        first.cancel()
        second.cancel()
        val next = CountDownLatch(1)
        val _ = request("next", listener(onEnd = { next.countDown() }))
        release.countDown()

        next.awaitOrFail("the worker never moved on")
        assertTrue(asked.isEmpty(), "asked about a job nobody wanted: $asked")
    }

    @Test
    fun `a visible request moves its queued image ahead of earlier preloads`() {
        val release = enhancer.holdWorker()
        val order = ConcurrentLinkedQueue<String>()
        val done = CountDownLatch(2)
        val _ = request("other", listener(wanted = { order += "other"; true }, onEnd = { done.countDown() }))
        val _ = request("page", listener(wanted = { order += "page"; true }, onEnd = { done.countDown() }))
        val _ = request("page", listener(), ImageEnhancer.Priority.VISIBLE)
        release.countDown()

        done.awaitOrFail("the queued jobs never ran")
        assertEquals(listOf("page", "other"), order.toList())
    }

    private fun request(
        key: String,
        listener: ImageEnhancer.Listener,
        priority: ImageEnhancer.Priority = ImageEnhancer.Priority.PRELOAD_NEXT,
    ) = enhancer.enqueue(key, key, priority, { null }, listener)
}
