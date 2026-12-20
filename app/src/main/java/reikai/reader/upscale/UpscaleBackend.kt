package reikai.reader.upscale

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.ByteBuffer

/**
 * Hardware-agnostic contract for on-device image super-resolution backends.
 *
 * Implementations (e.g. LiteRT Tensor G5 NPU today, or other NPU/GPU runtimes in the future) are
 * invoked serially on the upscaler's worker thread so they can reuse compiled graphs and I/O
 * buffers across pages.
 */
interface UpscaleBackend : AutoCloseable {

    val id: String

    /** Human-readable status for the settings screen. */
    fun probeStatus(context: Context): BackendProbe

    /** Ensures [modelFile] matching [spec] is compiled/loaded on the target accelerator. */
    fun ensureLoaded(context: Context, modelFile: File, spec: UpscaleModelSpec)

    /**
     * Upscales [srcBitmap] (`ARGB_8888`) into [outRgba] (direct `RGBA8888` [ByteBuffer] of size
     * `width * scale * height * scale * 4`) for zero-copy WebGPU upload.
     *
     * Reads [srcBitmap] one tile-row band at a time to keep Java heap usage under ~2 MB even on
     * tall webtoon strips. Every [bandTileRows] rows (when > 0), invokes [onBandReady] with the
     * vertical output pixel range `[outY0, outY1)`.
     *
     * Returns `true` if all tiles completed, or `false` if [isCancelled] fired mid-image.
     */
    fun upscaleRgba(
        srcBitmap: Bitmap,
        outRgba: ByteBuffer,
        bandTileRows: Int,
        isCancelled: () -> Boolean,
        onTileProgress: ((doneTiles: Int, totalTiles: Int) -> Unit)? = null,
        onBandReady: ((outY0: Int, outY1: Int) -> Unit)? = null,
    ): Boolean

    /**
     * Upscales [srcBitmap] directly into [outBitmap] (`ARGB_8888`, `width * scale` by
     * `height * scale`) without allocating an intermediate `RGBA` [ByteBuffer].
     *
     * Used for post-download batch upscaling so peak Java heap stays minimal (< 5 MB) even on
     * ultra-tall webtoon strips.
     */
    fun upscaleToBitmap(
        srcBitmap: Bitmap,
        outBitmap: Bitmap,
        isCancelled: () -> Boolean,
        onTileProgress: ((doneTiles: Int, totalTiles: Int) -> Unit)? = null,
    ): Boolean

    /** Releases the currently loaded model while keeping the backend reusable. */
    fun unloadModel()
}

data class BackendProbe(
    val available: Boolean,
    val summary: String,
)
