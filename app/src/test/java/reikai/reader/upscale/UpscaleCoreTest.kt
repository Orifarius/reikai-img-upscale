package reikai.reader.upscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.PriorityBlockingQueue

class UpscaleCoreTest {

    @Test
    fun `built-in models have unique ids, valid strides, and default exists`() {
        val ids = BuiltInUpscaleModels.ALL.map { it.id }
        assertEquals(ids.size, ids.distinct().size)
        assertEquals(4, BuiltInUpscaleModels.ALL.size)
        assertNotNull(BuiltInUpscaleModels.findById(BuiltInUpscaleModels.DEFAULT_LIVE_ID))
        assertNotNull(BuiltInUpscaleModels.findById(BuiltInUpscaleModels.DEFAULT_DOWNLOAD_ID))
        for (model in BuiltInUpscaleModels.ALL) {
            assertTrue(model.stride > 0, "Invalid stride for ${model.id}")
            assertTrue(model.fileName.endsWith(".tflite"), "Invalid fileName for ${model.id}")
            assertTrue(model.shortTag.isNotBlank(), "Empty shortTag for ${model.id}")
            assertEquals(2, model.scale)
        }
    }

    @Test
    fun `priority queue serves newest visible page before preloads in reading order`() {
        val dummyListener = object : ImageEnhancer.Listener {
            override fun isStillWanted(): Boolean = true
            override fun onCachedFileReady(file: File) {}
            override fun onProgressiveBandReady(
                rgbaBuffer: ByteBuffer,
                outWidth: Int,
                outHeight: Int,
                bandOutY0: Int,
                bandOutY1: Int,
                firstBand: Boolean,
            ) {}
            override fun onComplete(rgbaBuffer: ByteBuffer, outWidth: Int, outHeight: Int, wasProgressive: Boolean) {}
        }

        val queue = PriorityBlockingQueue<ImageEnhancer.QueuedJob>()
        queue.offer(ImageEnhancer.QueuedJob("dl1", "dl1", ImageEnhancer.Priority.DOWNLOAD_BATCH, 0L, { null }, dummyListener))
        queue.offer(ImageEnhancer.QueuedJob("p2", "p2", ImageEnhancer.Priority.PRELOAD_NEXT, 1L, { null }, dummyListener))
        queue.offer(ImageEnhancer.QueuedJob("p3", "p3", ImageEnhancer.Priority.PRELOAD_NEXT, 2L, { null }, dummyListener))
        queue.offer(ImageEnhancer.QueuedJob("v1", "v1", ImageEnhancer.Priority.VISIBLE, 3L, { null }, dummyListener))
        queue.offer(ImageEnhancer.QueuedJob("v2", "v2", ImageEnhancer.Priority.VISIBLE, 4L, { null }, dummyListener))

        assertEquals("v2", queue.poll()?.key)
        assertEquals("v1", queue.poll()?.key)
        assertEquals("p2", queue.poll()?.key)
        assertEquals("p3", queue.poll()?.key)
        assertEquals("dl1", queue.poll()?.key)
    }
}
