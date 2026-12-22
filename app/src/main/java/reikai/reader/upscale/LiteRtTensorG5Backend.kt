package reikai.reader.upscale

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.min

/**
 * Pure-Kotlin LiteRT NPU backend targeting Google Tensor G5 TPU via AOT-compiled `.tflite` models.
 *
 * The tiling itself (grid, edge repeat, packing, kept centres, flat tiles) is [TileGrid], which tests cover.
 *
 * - Strict `CompiledModel.Options(Accelerator.NPU, Accelerator.NONE)`: no silent CPU fallback.
 * - The source is read one tile row at a time, so a tall strip never needs a second full-size copy. Each
 *   tile's output is a fresh array from LiteRT (about 3 MB at 512 x 512 RGB floats): 2.4.2 cannot read into
 *   one the caller keeps.
 * - A flat tile (every channel within 2 of the others: gutters, blank bubbles) skips the NPU and is filled
 *   with its midpoint colour, so it can differ from its source by 1 per channel.
 * - One tile's output unpacks on a helper thread while the NPU runs the next. A model with
 *   [UpscaleModelSpec.matchColor] has its colours corrected there too, see [ColorMatch].
 */
class LiteRtTensorG5Backend : UpscaleBackend {

    override val id: String = "litert_tensor_g5"

    private var env: Environment? = null
    private var model: CompiledModel? = null
    private var inputBuffers: List<TensorBuffer> = emptyList()
    private var outputBuffers: List<TensorBuffer> = emptyList()
    private var loadedPath: String? = null
    private var loadedLength: Long = -1L
    private var loadedSpec: UpscaleModelSpec? = null

    // Reusable scratch buffers to keep Java heap pressure minimal across hundreds of webtoon tiles
    private var tileInputFloat: FloatArray = FloatArray(0)
    private var tileInputInt8: ByteArray = ByteArray(0)
    private var srcBandPixels: IntArray = IntArray(0)
    private var tileOutArgb: IntArray = IntArray(0)
    private var tileOutFloat: FloatArray = FloatArray(0)

    // Single-thread helper so output tile unpack + Bitmap.setPixels / ByteBuffer scatter overlaps
    // with the next tile's TPU execution without concurrent Bitmap mutations.
    private val unpackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Reikai-TPU-Unpack").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    @Volatile
    private var cachedProbe: BackendProbe? = null

    override fun probeStatus(context: Context): BackendProbe {
        cachedProbe?.let { return it }
        val probe = try {
            val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown"
            createEnvironment(context).use { testEnv ->
                val accelerators = testEnv.getAvailableAccelerators()
                val hasNpu = Accelerator.NPU in accelerators
                if (hasNpu) {
                    BackendProbe(available = true, summary = "NPU ready ($soc)")
                } else {
                    BackendProbe(available = false, summary = "No LiteRT NPU accelerator ($soc)")
                }
            }
        } catch (t: Throwable) {
            logcat(LogPriority.WARN, t) { "LiteRT NPU probe failed" }
            BackendProbe(available = false, summary = "NPU unavailable: ${t.message ?: t.javaClass.simpleName}")
        }
        cachedProbe = probe
        return probe
    }

    override fun ensureLoaded(context: Context, modelFile: File, spec: UpscaleModelSpec) {
        val path = modelFile.absolutePath
        val len = modelFile.length()
        if (model != null && loadedPath == path && loadedLength == len && loadedSpec == spec) {
            return
        }

        unloadModel()

        val currentEnv = env ?: createEnvironment(context).also { env = it }
        val options = CompiledModel.Options(Accelerator.NPU, Accelerator.NONE)
        val compiled = try {
            CompiledModel.create(path, options, currentEnv)
        } catch (e: Exception) {
            // An AOT model is built for one LiteRT and NPU driver: an app or Android update can leave it behind.
            throw IllegalStateException(
                "${spec.shortTag} would not load on the NPU; it may need compiling again for this app " +
                    "and Android version (${e.message ?: e.javaClass.simpleName})",
                e,
            )
        }
        val inBufs = compiled.createInputBuffers()
        val outBufs = compiled.createOutputBuffers()

        model = compiled
        inputBuffers = inBufs
        outputBuffers = outBufs
        loadedPath = path
        loadedLength = len
        loadedSpec = spec

        val inElems = spec.tileSize * spec.tileSize * 3
        if (tileInputFloat.size != inElems) {
            tileInputFloat = FloatArray(inElems)
        }
        if (spec.ioType == UpscaleIoType.INT8 && tileInputInt8.size != inElems) {
            tileInputInt8 = ByteArray(inElems)
        }
        val outPixelsPerTile = (spec.tileSize * spec.scale) * (spec.tileSize * spec.scale)
        if (tileOutArgb.size != outPixelsPerTile) {
            tileOutArgb = IntArray(outPixelsPerTile)
        }

        logcat(LogPriority.INFO) { "Loaded Tensor G5 TPU model: ${spec.displayName} (${modelFile.name})" }
    }

    override fun upscaleRgba(
        srcBitmap: Bitmap,
        outRgba: ByteBuffer,
        bandTileRows: Int,
        isCancelled: () -> Boolean,
        onTileProgress: ((doneTiles: Int, totalTiles: Int) -> Unit)?,
        onBandReady: ((outY0: Int, outY1: Int) -> Unit)?,
    ): Boolean {
        val spec = loadedSpec?.takeIf { model != null } ?: error("Model not loaded")
        val grid = TileGrid(srcBitmap.width, srcBitmap.height, spec.tileSize, spec.pad, spec.scale)
        val match = if (spec.matchColor) ColorMatch.of(grid) else null
        val unpack = UnpackPipeline()
        var bandStartOutY = 0
        try {
            val completed = grid.runTiles(
                band = bandFor(grid),
                work = object : TileWork {
                    override fun readBand(band: IntArray, y0: Int, rows: Int) =
                        srcBitmap.getPixels(band, 0, grid.width, 0, y0, grid.width, rows)

                    override fun flat(region: TileRegion, rgb: Int) = unpack.handOff { grid.fill(region, rgb, outRgba) }

                    override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) = infer(
                        grid, region, band, bandY0, bandRows, match, unpack,
                        float = { grid.unpackFloat(it, region, outRgba) },
                        int8 = { grid.unpackInt8(it, region, spec.outScale, spec.outZeroPoint, outRgba) },
                    )

                    override fun rowDone(row: Int) {
                        if (bandTileRows <= 0 || onBandReady == null) return
                        if ((row + 1) % bandTileRows != 0 && row != grid.rows - 1) return
                        unpack.drain()
                        val bandEndOutY = grid.outRowsDone(row)
                        if (bandEndOutY > bandStartOutY) {
                            onBandReady(bandStartOutY, bandEndOutY)
                            bandStartOutY = bandEndOutY
                        }
                    }
                },
                isCancelled = isCancelled,
                onTile = onTileProgress,
            )
            if (completed) unpack.drain()
            return completed
        } finally {
            unpack.abandon()
        }
    }

    override fun upscaleToBitmap(
        srcBitmap: Bitmap,
        outBitmap: Bitmap,
        isCancelled: () -> Boolean,
        onTileProgress: ((doneTiles: Int, totalTiles: Int) -> Unit)?,
    ): Boolean {
        val spec = loadedSpec?.takeIf { model != null } ?: error("Model not loaded")
        val grid = TileGrid(srcBitmap.width, srcBitmap.height, spec.tileSize, spec.pad, spec.scale)
        // One unpack at a time, so the tiles take turns with this scratch.
        val argb = tileOutArgb
        fun TileRegion.set() = outBitmap.setPixels(argb, 0, keepW, outX, outY, keepW, keepH)
        val match = if (spec.matchColor) ColorMatch.of(grid) else null
        val unpack = UnpackPipeline()
        try {
            val completed = grid.runTiles(
                band = bandFor(grid),
                work = object : TileWork {
                    override fun readBand(band: IntArray, y0: Int, rows: Int) =
                        srcBitmap.getPixels(band, 0, grid.width, 0, y0, grid.width, rows)

                    override fun flat(region: TileRegion, rgb: Int) = unpack.handOff {
                        fill(region, rgb, argb)
                        region.set()
                    }

                    override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) = infer(
                        grid, region, band, bandY0, bandRows, match, unpack,
                        float = {
                            grid.unpackFloat(it, region, argb)
                            region.set()
                        },
                        int8 = {
                            grid.unpackInt8(it, region, spec.outScale, spec.outZeroPoint, argb)
                            region.set()
                        },
                    )
                },
                isCancelled = isCancelled,
                onTile = onTileProgress,
            )
            if (completed) unpack.drain()
            return completed
        } finally {
            unpack.abandon()
        }
    }

    /**
     * Packs [region]'s input, runs the model on it, and hands the output to the unpack thread, which reads
     * it with [float] or [int8] as the model's output type is. [match] corrects floats, so an int8 output
     * becomes them first.
     */
    private fun infer(
        grid: TileGrid,
        region: TileRegion,
        band: IntArray,
        bandY0: Int,
        bandRows: Int,
        match: ColorMatch?,
        unpack: UnpackPipeline,
        float: (FloatArray) -> Unit,
        int8: (ByteArray) -> Unit,
    ) {
        val activeModel = model ?: error("Model not loaded")
        val spec = loadedSpec ?: error("Model spec not loaded")
        val inBuf = inputBuffers[0]
        val outBuf = outputBuffers[0]
        // Read now: the band holds the next row by the time the output unpacks.
        val tone = match?.source(band, bandY0, bandRows, region)
        if (spec.ioType == UpscaleIoType.INT8) {
            grid.packInt8(band, bandY0, bandRows, region, spec.inScale, spec.inZeroPoint, tileInputInt8)
            inBuf.writeInt8(tileInputInt8)
            activeModel.run(inputBuffers, outputBuffers)
            val out = outBuf.readInt8()
            unpack.handOff {
                if (match != null && tone != null) {
                    if (tileOutFloat.size != out.size) tileOutFloat = FloatArray(out.size)
                    dequantize(out, spec.outScale, spec.outZeroPoint, tileOutFloat)
                    match.apply(tileOutFloat, tone, region)
                    float(tileOutFloat)
                } else {
                    int8(out)
                }
            }
        } else {
            grid.packFloat(band, bandY0, bandRows, region, tileInputFloat)
            inBuf.writeFloat(tileInputFloat)
            activeModel.run(inputBuffers, outputBuffers)
            val out = outBuf.readFloat()
            unpack.handOff {
                if (match != null && tone != null) match.apply(out, tone, region)
                float(out)
            }
        }
    }

    /**
     * One tile unpacks while the NPU runs the next. Waiting for it before handing off another keeps a fast
     * model from piling up a tile's output array per tile, and lets an unpack's failure surface.
     */
    private inner class UnpackPipeline {
        private var pending: Future<*>? = null

        fun handOff(unpack: () -> Unit) {
            pending?.get()
            pending = unpackExecutor.submit(Runnable { unpack() })
        }

        /** Waits for the last unpack, failing as it did. */
        fun drain() {
            pending?.get()
            pending = null
        }

        /** Waits for the last unpack before the buffers it writes go back, whatever it did. */
        fun abandon() {
            try {
                pending?.get()
            } catch (_: Exception) {
                // The run is ending anyway; its own failure is the one that counts.
            }
        }
    }

    /** Source rows for one tile row of [grid]. */
    private fun bandFor(grid: TileGrid): IntArray {
        val needed = grid.width * min(grid.tile, grid.height)
        if (srcBandPixels.size < needed) {
            srcBandPixels = IntArray(needed)
        }
        return srcBandPixels
    }

    override fun unloadModel() {
        inputBuffers.forEach { runCatching { it.close() } }
        outputBuffers.forEach { runCatching { it.close() } }
        inputBuffers = emptyList()
        outputBuffers = emptyList()
        runCatching { model?.close() }
        model = null
        loadedPath = null
        loadedLength = -1L
        loadedSpec = null
        srcBandPixels = IntArray(0)
        tileOutArgb = IntArray(0)
        tileOutFloat = FloatArray(0)
    }

    override fun close() {
        unloadModel()
        runCatching { env?.close() }
        env = null
        unpackExecutor.shutdownNow()
    }

    private fun createEnvironment(context: Context): Environment {
        val libDir = context.applicationInfo.nativeLibraryDir
        return Environment.create(
            context = context,
            options = mapOf(
                Environment.Option.DispatchLibraryDir to libDir,
                Environment.Option.CompilerPluginLibraryDir to libDir,
            ),
            enableCompilerCache = false,
        )
    }
}
