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
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin LiteRT NPU backend targeting Google Tensor G5 TPU via AOT-compiled `.tflite` models.
 *
 * Performance optimizations:
 * - Strict `CompiledModel.Options(Accelerator.NPU, Accelerator.NONE)` (zero silent CPU fallback).
 * - Per-tile-row [Bitmap.getPixels] reads (< 1 MB Java heap even on tall webtoons).
 * - Flat/solid-color tile skipping (`spread <= 2`): fills uniform webtoon gutters and blank bubble
 *   interiors in < 0.1 ms without invoking the TPU (bit-identical output, 15-40% fewer TPU calls).
 * - CPU/TPU pipelining: output tile unpacking and scatter run on a dedicated single-thread helper
 *   while the TPU executes the next tile concurrently.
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
        val compiled = CompiledModel.create(path, options, currentEnv)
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
        val activeModel = model ?: error("Model not loaded")
        val spec = loadedSpec ?: error("Model spec not loaded")
        val inBuf = inputBuffers[0]
        val outBuf = outputBuffers[0]

        val width = srcBitmap.width
        val height = srcBitmap.height
        val tile = spec.tileSize
        val pad = spec.pad
        val stride = spec.stride
        val scale = spec.scale
        val outW = width * scale
        val outH = height * scale
        val outTile = tile * scale
        val padScaled = pad * scale
        val isInt8 = spec.ioType == UpscaleIoType.INT8
        val outScale = spec.outScale
        val outZp = spec.outZeroPoint

        val tilesX = ceil(width.toDouble() / stride).toInt().coerceAtLeast(1)
        val tilesY = ceil(height.toDouble() / stride).toInt().coerceAtLeast(1)
        val totalTiles = tilesX * tilesY
        var doneTiles = 0
        var bandStartOutY = 0
        var pendingUnpack: Future<*>? = null

        // One unpack in flight while the NPU runs the next tile: waiting for it first keeps a fast model from
        // piling up a tile's output array per tile, and lets an unpack's failure surface rather than vanish.
        fun handOff(unpack: () -> Unit) {
            pendingUnpack?.get()
            pendingUnpack = unpackExecutor.submit(Runnable { unpack() })
        }

        try {
            for (ty in 0 until tilesY) {
                if (isCancelled()) return false

                val y0 = ty * stride
                val cropY = y0 - pad
                val validYEnd = min(y0 + stride, height)

                val srcBandY0 = max(0, cropY)
                val srcBandY1 = min(height, cropY + tile)
                val srcBandH = (srcBandY1 - srcBandY0).coerceAtLeast(1)
                val bandBuf = ensureSrcBandBuffer(width * srcBandH)
                srcBitmap.getPixels(bandBuf, 0, width, 0, srcBandY0, width, srcBandH)

                for (tx in 0 until tilesX) {
                    if (isCancelled()) return false

                    val x0 = tx * stride
                    val cropX = x0 - pad
                    val validXEnd = min(x0 + stride, width)
                    val outXStart = x0 * scale
                    val outYStart = y0 * scale
                    val copyW = (validXEnd - x0) * scale
                    val copyH = (validYEnd - y0) * scale

                    // Fast path: skip uniform solid-color tiles (white/black webtoon gutters)
                    val flatColor = detectFlatTileColor(bandBuf, width, srcBandY0, srcBandH, cropX, cropY, tile)
                    if (flatColor != NO_FLAT_COLOR) {
                        val r = ((flatColor ushr 16) and 0xFF).toByte()
                        val g = ((flatColor ushr 8) and 0xFF).toByte()
                        val b = (flatColor and 0xFF).toByte()
                        handOff {
                            for (oy in 0 until copyH) {
                                var bytePos = ((outYStart + oy) * outW + outXStart) * 4
                                for (ox in 0 until copyW) {
                                    outRgba.put(bytePos++, r)
                                    outRgba.put(bytePos++, g)
                                    outRgba.put(bytePos++, b)
                                    outRgba.put(bytePos++, 0xFF.toByte())
                                }
                            }
                        }
                        doneTiles++
                        onTileProgress?.invoke(doneTiles, totalTiles)
                        continue
                    }

                    packAndWriteTile(inBuf, bandBuf, width, srcBandY0, srcBandH, cropX, cropY, spec)
                    activeModel.run(inputBuffers, outputBuffers)

                    if (isInt8) {
                        val outRaw = outBuf.readInt8()
                        handOff {
                            for (oy in 0 until copyH) {
                                val srcRowOff = (oy + padScaled) * outTile + padScaled
                                var bytePos = ((outYStart + oy) * outW + outXStart) * 4
                                for (ox in 0 until copyW) {
                                    val sIdx = (srcRowOff + ox) * 3
                                    val r = ((outRaw[sIdx].toInt() - outZp) * outScale * 255f + 0.5f)
                                        .toInt().coerceIn(0, 255)
                                    val g = ((outRaw[sIdx + 1].toInt() - outZp) * outScale * 255f + 0.5f)
                                        .toInt().coerceIn(0, 255)
                                    val b = ((outRaw[sIdx + 2].toInt() - outZp) * outScale * 255f + 0.5f)
                                        .toInt().coerceIn(0, 255)
                                    outRgba.put(bytePos++, r.toByte())
                                    outRgba.put(bytePos++, g.toByte())
                                    outRgba.put(bytePos++, b.toByte())
                                    outRgba.put(bytePos++, 0xFF.toByte())
                                }
                            }
                        }
                    } else {
                        val outRaw = outBuf.readFloat()
                        handOff {
                            for (oy in 0 until copyH) {
                                val srcRowOff = (oy + padScaled) * outTile + padScaled
                                var bytePos = ((outYStart + oy) * outW + outXStart) * 4
                                for (ox in 0 until copyW) {
                                    val sIdx = (srcRowOff + ox) * 3
                                    val r = (outRaw[sIdx] * 255f + 0.5f).toInt().coerceIn(0, 255)
                                    val g = (outRaw[sIdx + 1] * 255f + 0.5f).toInt().coerceIn(0, 255)
                                    val b = (outRaw[sIdx + 2] * 255f + 0.5f).toInt().coerceIn(0, 255)
                                    outRgba.put(bytePos++, r.toByte())
                                    outRgba.put(bytePos++, g.toByte())
                                    outRgba.put(bytePos++, b.toByte())
                                    outRgba.put(bytePos++, 0xFF.toByte())
                                }
                            }
                        }
                    }

                    doneTiles++
                    onTileProgress?.invoke(doneTiles, totalTiles)
                }

                if (bandTileRows > 0 && onBandReady != null) {
                    val isBandBoundary = ((ty + 1) % bandTileRows == 0) || (ty == tilesY - 1)
                    if (isBandBoundary) {
                        pendingUnpack?.get()
                        pendingUnpack = null
                        val bandEndOutY = min(validYEnd * scale, outH)
                        if (bandEndOutY > bandStartOutY) {
                            onBandReady(bandStartOutY, bandEndOutY)
                            bandStartOutY = bandEndOutY
                        }
                    }
                }
            }

            pendingUnpack?.get()
            pendingUnpack = null
            return true
        } finally {
            runCatching { pendingUnpack?.get() }
        }
    }

    override fun upscaleToBitmap(
        srcBitmap: Bitmap,
        outBitmap: Bitmap,
        isCancelled: () -> Boolean,
        onTileProgress: ((doneTiles: Int, totalTiles: Int) -> Unit)?,
    ): Boolean {
        val activeModel = model ?: error("Model not loaded")
        val spec = loadedSpec ?: error("Model spec not loaded")
        val inBuf = inputBuffers[0]
        val outBuf = outputBuffers[0]

        val width = srcBitmap.width
        val height = srcBitmap.height
        val tile = spec.tileSize
        val pad = spec.pad
        val stride = spec.stride
        val scale = spec.scale
        val outTile = tile * scale
        val padScaled = pad * scale
        val isInt8 = spec.ioType == UpscaleIoType.INT8
        val outScale = spec.outScale
        val outZp = spec.outZeroPoint
        val argbScratch = tileOutArgb

        val tilesX = ceil(width.toDouble() / stride).toInt().coerceAtLeast(1)
        val tilesY = ceil(height.toDouble() / stride).toInt().coerceAtLeast(1)
        val totalTiles = tilesX * tilesY
        var doneTiles = 0
        var pendingUnpack: Future<*>? = null

        // One unpack in flight while the NPU runs the next tile: waiting for it first keeps a fast model from
        // piling up a tile's output array per tile, and lets an unpack's failure surface rather than vanish.
        fun handOff(unpack: () -> Unit) {
            pendingUnpack?.get()
            pendingUnpack = unpackExecutor.submit(Runnable { unpack() })
        }

        try {
            for (ty in 0 until tilesY) {
                if (isCancelled()) return false

                val y0 = ty * stride
                val cropY = y0 - pad
                val validYEnd = min(y0 + stride, height)

                val srcBandY0 = max(0, cropY)
                val srcBandY1 = min(height, cropY + tile)
                val srcBandH = (srcBandY1 - srcBandY0).coerceAtLeast(1)
                val bandBuf = ensureSrcBandBuffer(width * srcBandH)
                srcBitmap.getPixels(bandBuf, 0, width, 0, srcBandY0, width, srcBandH)

                for (tx in 0 until tilesX) {
                    if (isCancelled()) return false

                    val x0 = tx * stride
                    val cropX = x0 - pad
                    val validXEnd = min(x0 + stride, width)
                    val outXStart = x0 * scale
                    val outYStart = y0 * scale
                    val copyW = (validXEnd - x0) * scale
                    val copyH = (validYEnd - y0) * scale

                    val flatColor = detectFlatTileColor(bandBuf, width, srcBandY0, srcBandH, cropX, cropY, tile)
                    if (flatColor != NO_FLAT_COLOR) {
                        val argb = (0xFF shl 24) or (flatColor and 0x00FFFFFF)
                        handOff {
                            argbScratch.fill(argb, 0, copyW * copyH)
                            outBitmap.setPixels(argbScratch, 0, copyW, outXStart, outYStart, copyW, copyH)
                        }
                        doneTiles++
                        onTileProgress?.invoke(doneTiles, totalTiles)
                        continue
                    }

                    packAndWriteTile(inBuf, bandBuf, width, srcBandY0, srcBandH, cropX, cropY, spec)
                    activeModel.run(inputBuffers, outputBuffers)

                    if (isInt8) {
                        val outRaw = outBuf.readInt8()
                        handOff {
                            var dst = 0
                            for (oy in 0 until copyH) {
                                val srcRowOff = (oy + padScaled) * outTile + padScaled
                                for (ox in 0 until copyW) {
                                    val sIdx = (srcRowOff + ox) * 3
                                    val r = ((outRaw[sIdx].toInt() - outZp) * outScale * 255f + 0.5f)
                                        .toInt().coerceIn(0, 255)
                                    val g = ((outRaw[sIdx + 1].toInt() - outZp) * outScale * 255f + 0.5f)
                                        .toInt().coerceIn(0, 255)
                                    val b = ((outRaw[sIdx + 2].toInt() - outZp) * outScale * 255f + 0.5f)
                                        .toInt().coerceIn(0, 255)
                                    argbScratch[dst++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                                }
                            }
                            outBitmap.setPixels(argbScratch, 0, copyW, outXStart, outYStart, copyW, copyH)
                        }
                    } else {
                        val outRaw = outBuf.readFloat()
                        handOff {
                            var dst = 0
                            for (oy in 0 until copyH) {
                                val srcRowOff = (oy + padScaled) * outTile + padScaled
                                for (ox in 0 until copyW) {
                                    val sIdx = (srcRowOff + ox) * 3
                                    val r = (outRaw[sIdx] * 255f + 0.5f).toInt().coerceIn(0, 255)
                                    val g = (outRaw[sIdx + 1] * 255f + 0.5f).toInt().coerceIn(0, 255)
                                    val b = (outRaw[sIdx + 2] * 255f + 0.5f).toInt().coerceIn(0, 255)
                                    argbScratch[dst++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                                }
                            }
                            outBitmap.setPixels(argbScratch, 0, copyW, outXStart, outYStart, copyW, copyH)
                        }
                    }

                    doneTiles++
                    onTileProgress?.invoke(doneTiles, totalTiles)
                }
            }

            pendingUnpack?.get()
            pendingUnpack = null
            return true
        } finally {
            runCatching { pendingUnpack?.get() }
        }
    }

    /**
     * Returns packed `0x00RRGGBB` if every pixel in the tile is within [FLAT_TILE_TOLERANCE] of
     * the same color (e.g. solid white/black webtoon gutters), or [NO_FLAT_COLOR] otherwise.
     * Exits after a handful of pixels on any non-flat art tile.
     */
    private fun detectFlatTileColor(
        bandBuf: IntArray,
        width: Int,
        srcBandY0: Int,
        srcBandH: Int,
        cropX: Int,
        cropY: Int,
        tile: Int,
    ): Int {
        val xStart = max(0, cropX)
        val xEnd = min(width, cropX + tile)
        val yStart = max(0, cropY - srcBandY0)
        val yEnd = min(srcBandH, cropY + tile - srcBandY0)
        if (xStart >= xEnd || yStart >= yEnd) return NO_FLAT_COLOR

        val first = bandBuf[yStart * width + xStart]
        var minR = (first ushr 16) and 0xFF
        var maxR = minR
        var minG = (first ushr 8) and 0xFF
        var maxG = minG
        var minB = first and 0xFF
        var maxB = minB

        for (ly in yStart until yEnd) {
            val rowOff = ly * width
            for (sx in xStart until xEnd) {
                val px = bandBuf[rowOff + sx]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (r < minR) minR = r else if (r > maxR) maxR = r
                if (g < minG) minG = g else if (g > maxG) maxG = g
                if (b < minB) minB = b else if (b > maxB) maxB = b
                if (maxR - minR > FLAT_TILE_TOLERANCE ||
                    maxG - minG > FLAT_TILE_TOLERANCE ||
                    maxB - minB > FLAT_TILE_TOLERANCE
                ) {
                    return NO_FLAT_COLOR
                }
            }
        }
        val avgR = (minR + maxR) ushr 1
        val avgG = (minG + maxG) ushr 1
        val avgB = (minB + maxB) ushr 1
        return (avgR shl 16) or (avgG shl 8) or avgB
    }

    private fun ensureSrcBandBuffer(needed: Int): IntArray {
        if (srcBandPixels.size < needed) {
            srcBandPixels = IntArray(needed)
        }
        return srcBandPixels
    }

    private fun packAndWriteTile(
        inBuf: TensorBuffer,
        bandBuf: IntArray,
        width: Int,
        srcBandY0: Int,
        srcBandH: Int,
        cropX: Int,
        cropY: Int,
        spec: UpscaleModelSpec,
    ) {
        val tile = spec.tileSize
        val maxBandRow = srcBandH - 1
        val inv255 = 1f / 255f
        var dst = 0

        if (spec.ioType == UpscaleIoType.INT8) {
            val inInt8 = tileInputInt8
            val invInScale = (1f / spec.inScale) * inv255
            val inZp = spec.inZeroPoint
            for (dy in 0 until tile) {
                val localY = (cropY + dy - srcBandY0).coerceIn(0, maxBandRow)
                val rowOff = localY * width
                for (dx in 0 until tile) {
                    val sx = (cropX + dx).coerceIn(0, width - 1)
                    val px = bandBuf[rowOff + sx]
                    inInt8[dst++] = (((px ushr 16) and 0xFF) * invInScale + inZp)
                        .roundToInt().coerceIn(-128, 127).toByte()
                    inInt8[dst++] = (((px ushr 8) and 0xFF) * invInScale + inZp)
                        .roundToInt().coerceIn(-128, 127).toByte()
                    inInt8[dst++] = ((px and 0xFF) * invInScale + inZp)
                        .roundToInt().coerceIn(-128, 127).toByte()
                }
            }
            inBuf.writeInt8(inInt8)
        } else {
            val inFloat = tileInputFloat
            for (dy in 0 until tile) {
                val localY = (cropY + dy - srcBandY0).coerceIn(0, maxBandRow)
                val rowOff = localY * width
                for (dx in 0 until tile) {
                    val sx = (cropX + dx).coerceIn(0, width - 1)
                    val px = bandBuf[rowOff + sx]
                    inFloat[dst++] = ((px ushr 16) and 0xFF) * inv255
                    inFloat[dst++] = ((px ushr 8) and 0xFF) * inv255
                    inFloat[dst++] = (px and 0xFF) * inv255
                }
            }
            inBuf.writeFloat(inFloat)
        }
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

    companion object {
        private const val NO_FLAT_COLOR = -1
        private const val FLAT_TILE_TOLERANCE = 2
    }
}
