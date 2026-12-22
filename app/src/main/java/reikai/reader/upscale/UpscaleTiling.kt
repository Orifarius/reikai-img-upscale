package reikai.reader.upscale

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One model call: the [TileGrid.tile]-square input read from ([cropX], [cropY]), which may start before
 * the image or run past it (the edge pixels repeat), and the centre of its output kept at ([outX], [outY]),
 * [keepW] x [keepH] output pixels.
 */
internal class TileRegion(
    val cropX: Int,
    val cropY: Int,
    val outX: Int,
    val outY: Int,
    val keepW: Int,
    val keepH: Int,
)

/**
 * How a [width] x [height] image splits into [tile]-pixel model inputs for a model that scales by [scale].
 * Each input overlaps its neighbours by [pad] on every side and keeps only its centre, [stride] wide, so the
 * kept parts cover the output once, with no gap and no overlap.
 */
internal class TileGrid(
    val width: Int,
    val height: Int,
    val tile: Int,
    val pad: Int,
    val scale: Int,
) {
    val stride = tile - 2 * pad
    val columns = ((width + stride - 1) / stride).coerceAtLeast(1)
    val rows = ((height + stride - 1) / stride).coerceAtLeast(1)
    val count = columns * rows
    val outWidth = width * scale
    val outHeight = height * scale

    /** The model's output tile side, and how far into it the kept centre starts. */
    val outTile = tile * scale
    val outPad = pad * scale

    init {
        require(stride > 0) { "pad $pad leaves no centre in a $tile px tile" }
    }

    /** The first source row tile row [row] reads. */
    fun bandY0(row: Int): Int = max(0, row * stride - pad)

    /** How many source rows tile row [row] reads from [bandY0]; never more than [tile]. */
    fun bandRows(row: Int): Int = (min(height, row * stride - pad + tile) - bandY0(row)).coerceAtLeast(1)

    fun region(column: Int, row: Int): TileRegion {
        val x0 = column * stride
        val y0 = row * stride
        return TileRegion(
            cropX = x0 - pad,
            cropY = y0 - pad,
            outX = x0 * scale,
            outY = y0 * scale,
            keepW = (min(x0 + stride, width) - x0) * scale,
            keepH = (min(y0 + stride, height) - y0) * scale,
        )
    }

    /** The output rows finished once tile row [row] is: everything above this one. */
    fun outRowsDone(row: Int): Int = min(min(row * stride + stride, height) * scale, outHeight)
}

/** Where [TileGrid.runTiles] reads a tile row's source and sends each tile. */
internal interface TileWork {
    /** Fills [band] with source rows [y0] until [y0] + [rows] as packed ARGB, [TileGrid.width] per row. */
    fun readBand(band: IntArray, y0: Int, rows: Int)

    /** A tile of one colour, `0x00RRGGBB`: no model call, its kept part is that colour. */
    fun flat(region: TileRegion, rgb: Int)

    /** Any other tile: its input lies in [band], which holds source rows from [bandY0], [bandRows] of them. */
    fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int)

    /** Tile row [row] is through; [onTile] has reported every tile in it. */
    fun rowDone(row: Int) {}
}

/**
 * Runs every tile of the grid in reading order through [work], reading one tile row of source at a time.
 * [band] holds at least `width * min(tile, height)` pixels. Returns false once [isCancelled] says so.
 */
internal fun TileGrid.runTiles(
    band: IntArray,
    work: TileWork,
    isCancelled: () -> Boolean,
    onTile: ((done: Int, total: Int) -> Unit)? = null,
): Boolean {
    var done = 0
    for (row in 0 until rows) {
        if (isCancelled()) return false
        val bandY0 = bandY0(row)
        val bandRows = bandRows(row)
        work.readBand(band, bandY0, bandRows)
        for (column in 0 until columns) {
            if (isCancelled()) return false
            val region = region(column, row)
            val flat = flatColor(band, bandY0, bandRows, region)
            if (flat != NO_FLAT_COLOR) {
                work.flat(region, flat)
            } else {
                work.tile(region, band, bandY0, bandRows)
            }
            onTile?.invoke(++done, count)
        }
        work.rowDone(row)
    }
    return true
}

/**
 * `0x00RRGGBB` when every input pixel of [region] lies within [FLAT_TILE_TOLERANCE] of the others per
 * channel (a gutter, a blank bubble), else [NO_FLAT_COLOR]. The colour is the midpoint of each channel's
 * range, so a tile that varies by up to the tolerance comes out as that one colour, not its own pixels.
 */
internal fun TileGrid.flatColor(band: IntArray, bandY0: Int, bandRows: Int, region: TileRegion): Int {
    val xStart = max(0, region.cropX)
    val xEnd = min(width, region.cropX + tile)
    val yStart = max(0, region.cropY - bandY0)
    val yEnd = min(bandRows, region.cropY + tile - bandY0)
    if (xStart >= xEnd || yStart >= yEnd) return NO_FLAT_COLOR

    val first = band[yStart * width + xStart]
    var minR = (first ushr 16) and 0xFF
    var maxR = minR
    var minG = (first ushr 8) and 0xFF
    var maxG = minG
    var minB = first and 0xFF
    var maxB = minB
    for (ly in yStart until yEnd) {
        val rowOff = ly * width
        for (sx in xStart until xEnd) {
            val px = band[rowOff + sx]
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
    return (((minR + maxR) ushr 1) shl 16) or (((minG + maxG) ushr 1) shl 8) or ((minB + maxB) ushr 1)
}

/** [region]'s input as RGB floats in 0..1, row by row, into [dst]; past the image the edge pixel repeats. */
internal fun TileGrid.packFloat(band: IntArray, bandY0: Int, bandRows: Int, region: TileRegion, dst: FloatArray) {
    val inv255 = 1f / 255f
    var i = 0
    forEachInput(band, bandY0, bandRows, region) { px ->
        dst[i++] = ((px ushr 16) and 0xFF) * inv255
        dst[i++] = ((px ushr 8) and 0xFF) * inv255
        dst[i++] = (px and 0xFF) * inv255
    }
}

/** As [packFloat], quantized for a model whose input is int8 with [inScale] and [inZeroPoint]. */
internal fun TileGrid.packInt8(
    band: IntArray,
    bandY0: Int,
    bandRows: Int,
    region: TileRegion,
    inScale: Float,
    inZeroPoint: Int,
    dst: ByteArray,
) {
    val step = 1f / (inScale * 255f)
    fun q(v: Int) = (v * step + inZeroPoint).roundToInt().coerceIn(-128, 127).toByte()
    var i = 0
    forEachInput(band, bandY0, bandRows, region) { px ->
        dst[i++] = q((px ushr 16) and 0xFF)
        dst[i++] = q((px ushr 8) and 0xFF)
        dst[i++] = q(px and 0xFF)
    }
}

/** Each pixel of [region]'s input, row by row; past the image the edge pixel repeats. */
internal inline fun TileGrid.forEachInput(
    band: IntArray,
    bandY0: Int,
    bandRows: Int,
    region: TileRegion,
    action: (px: Int) -> Unit,
) {
    val lastRow = bandRows - 1
    val lastColumn = width - 1
    for (dy in 0 until tile) {
        val rowOff = (region.cropY + dy - bandY0).coerceIn(0, lastRow) * width
        for (dx in 0 until tile) {
            action(band[rowOff + (region.cropX + dx).coerceIn(0, lastColumn)])
        }
    }
}

/** The kept centre of a model output, [src] as RGB floats in 0..1, written into RGBA [out]; alpha is opaque. */
internal fun TileGrid.unpackFloat(src: FloatArray, region: TileRegion, out: ByteBuffer) =
    forEachKept(region, { channel(src[it]) }) { _, column, row, r, g, b -> putRgba(out, region, column, row, r, g, b) }

/** As [unpackFloat], into packed ARGB [dst], [TileRegion.keepW] per row, for a bitmap. */
internal fun TileGrid.unpackFloat(src: FloatArray, region: TileRegion, dst: IntArray) =
    forEachKept(region, { channel(src[it]) }) { index, _, _, r, g, b -> dst[index] = argb(r, g, b) }

/** As [unpackFloat], for a model whose output is int8 with [outScale] and [outZeroPoint]. */
internal fun TileGrid.unpackInt8(src: ByteArray, region: TileRegion, outScale: Float, outZeroPoint: Int, out: ByteBuffer) =
    forEachKept(region, { channel((src[it] - outZeroPoint) * outScale) }) { _, column, row, r, g, b ->
        putRgba(out, region, column, row, r, g, b)
    }

internal fun TileGrid.unpackInt8(src: ByteArray, region: TileRegion, outScale: Float, outZeroPoint: Int, dst: IntArray) =
    forEachKept(region, { channel((src[it] - outZeroPoint) * outScale) }) { index, _, _, r, g, b ->
        dst[index] = argb(r, g, b)
    }

/** A whole int8 model output as the floats a float model gives, into [dst]. */
internal fun dequantize(src: ByteArray, scale: Float, zeroPoint: Int, dst: FloatArray) {
    for (i in src.indices) dst[i] = (src[i] - zeroPoint) * scale
}

/** Fills [region]'s kept part of RGBA [out] with [rgb]. */
internal fun TileGrid.fill(region: TileRegion, rgb: Int, out: ByteBuffer) {
    val r = (rgb ushr 16) and 0xFF
    val g = (rgb ushr 8) and 0xFF
    val b = rgb and 0xFF
    for (row in 0 until region.keepH) {
        for (column in 0 until region.keepW) putRgba(out, region, column, row, r, g, b)
    }
}

/** Fills packed ARGB [dst], [TileRegion.keepW] per row, with [rgb] for [region]'s kept part. */
internal fun fill(region: TileRegion, rgb: Int, dst: IntArray) =
    dst.fill(argb((rgb ushr 16) and 0xFF, (rgb ushr 8) and 0xFF, rgb and 0xFF), 0, region.keepW * region.keepH)

private fun channel(v: Float): Int = (v * 255f + 0.5f).toInt().coerceIn(0, 255)

private fun argb(r: Int, g: Int, b: Int): Int = (0xFF shl 24) or (r shl 16) or (g shl 8) or b

@Suppress("NOTHING_TO_INLINE")
private inline fun TileGrid.putRgba(out: ByteBuffer, region: TileRegion, column: Int, row: Int, r: Int, g: Int, b: Int) {
    val pos = ((region.outY + row) * outWidth + region.outX + column) * 4
    out.put(pos, r.toByte())
    out.put(pos + 1, g.toByte())
    out.put(pos + 2, b.toByte())
    out.put(pos + 3, OPAQUE)
}

/** Each kept pixel of [region], row by row: its [value]s for R, G and B, then [write] with its index in the kept part. */
private inline fun TileGrid.forEachKept(
    region: TileRegion,
    value: (srcIndex: Int) -> Int,
    write: (index: Int, column: Int, row: Int, r: Int, g: Int, b: Int) -> Unit,
) {
    var index = 0
    for (row in 0 until region.keepH) {
        val srcRow = (row + outPad) * outTile + outPad
        for (column in 0 until region.keepW) {
            val s = (srcRow + column) * 3
            write(index++, column, row, value(s), value(s + 1), value(s + 2))
        }
    }
}

internal const val NO_FLAT_COLOR = -1
private const val FLAT_TILE_TOLERANCE = 2
private const val OPAQUE = 0xFF.toByte()
