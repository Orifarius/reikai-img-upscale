package reikai.reader.upscale

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal const val TIMEOUT_SECONDS = 10L

/** An enhancer with live upscaling off: a job is polled and vetted, then ends cancelled, needing no NPU. */
internal fun idleEnhancer(): ImageEnhancer {
    val preferences = mockk<ReaderPreferences> {
        every { upscaleEnabled } returns mockk { every { get() } returns false }
    }
    return ImageEnhancer(mockk(), mockk(), mockk(), preferences)
}

internal fun CountDownLatch.awaitOrFail(message: String) =
    assertTrue(await(TIMEOUT_SECONDS, TimeUnit.SECONDS), message)

/** A reader request's listener: [onEnd] hears whichever way it ended. */
internal fun listener(wanted: () -> Boolean = { true }, onEnd: () -> Unit = {}) = object : ImageEnhancer.Listener {
    override fun isStillWanted() = wanted()
    override fun onCachedFileReady(file: File) = onEnd()
    override fun onProgressiveBandReady(
        rgbaBuffer: ByteBuffer,
        outWidth: Int,
        outHeight: Int,
        bandOutY0: Int,
        bandOutY1: Int,
        firstBand: Boolean,
    ) = Unit
    override fun onComplete(rgbaBuffer: ByteBuffer, outWidth: Int, outHeight: Int, wasProgressive: Boolean) = onEnd()
    override fun onSkippedOrFailed(reason: String) = onEnd()
    override fun onCancelled() = onEnd()
}

/** Holds the worker in a job until the returned latch is released, so the requests made meanwhile queue up. */
internal fun ImageEnhancer.holdWorker(): CountDownLatch {
    val busy = CountDownLatch(1)
    val release = CountDownLatch(1)
    val _ = enqueue(
        "busy",
        "busy",
        ImageEnhancer.Priority.PRELOAD_NEXT,
        { null },
        listener(
            onEnd = {
                busy.countDown()
                release.await()
            },
        ),
    )
    busy.awaitOrFail("the worker never took the busy job")
    return release
}
