package reikai.reader.upscale

/** One tile's source colour: the mean of each cell, RGB in 0..1, and whether the whole tile is grey. */
internal class SourceTone(val means: FloatArray, val gray: Boolean)

/**
 * Holds a model's output to its source's colour. Some models (Real-ESRGAN by 1 to 3 levels, more when
 * quantized) shift whole areas; this adds back the difference between the source's and the output's local
 * mean, so detail stays the model's and the tone is the page's own.
 *
 * The means are taken over cells of twice the tile overlap. That centres the outer cells on the edges of the
 * kept part, where the neighbouring tile averages the same source pixels, so the offsets meet at a seam
 * without a step; between cell centres they are interpolated.
 *
 * A grey tile also loses any tint the model gave its screentones, which are too fine for the means to catch.
 *
 * [source] may run on another thread than [apply]; [apply] keeps scratch, so one call at a time.
 */
internal class ColorMatch private constructor(private val grid: TileGrid) {

    private val cell = 2 * grid.pad
    private val cells = grid.tile / cell
    private val outCell = cell * grid.scale

    // Where each kept row or column falls between the cell centres.
    private val lower = IntArray(grid.stride * grid.scale) { (it / outCell).coerceAtMost(cells - 2) }
    private val fraction = FloatArray(lower.size) { (it + 0.5f) / outCell - lower[it] }

    private val offsets = FloatArray(cells * cells * 3)
    private val rowOffsets = FloatArray(cells * 3)

    /** The tone of [region]'s input, read as the model reads it. */
    fun source(band: IntArray, bandY0: Int, bandRows: Int, region: TileRegion): SourceTone {
        val sums = IntArray(cells * cells * 3)
        var gray = true
        var i = 0
        grid.forEachInput(band, bandY0, bandRows, region) { px ->
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            val at = (i / grid.tile / cell * cells + i % grid.tile / cell) * 3
            sums[at] += r
            sums[at + 1] += g
            sums[at + 2] += b
            if (gray && maxOf(r, g, b) - minOf(r, g, b) > GRAY_TOLERANCE) gray = false
            i++
        }
        val scale = 1f / (cell * cell * 255f)
        return SourceTone(FloatArray(sums.size) { sums[it] * scale }, gray)
    }

    /** Corrects the kept centre of [out], a whole model output as RGB floats in 0..1, towards [tone]. */
    fun apply(out: FloatArray, tone: SourceTone, region: TileRegion) {
        measure(out, tone)
        for (row in 0 until region.keepH) {
            val above = lower[row] * cells * 3
            val down = fraction[row]
            for (c in rowOffsets.indices) {
                val a = offsets[above + c]
                rowOffsets[c] = a + (offsets[above + cells * 3 + c] - a) * down
            }
            var i = ((row + grid.outPad) * grid.outTile + grid.outPad) * 3
            for (column in 0 until region.keepW) {
                val left = lower[column] * 3
                val across = fraction[column]
                for (c in left until left + 3) {
                    val a = rowOffsets[c]
                    out[i++] += a + (rowOffsets[c + 3] - a) * across
                }
            }
        }
    }

    /** Clamps [out], greys it for a grey [tone], and leaves each cell's distance from [tone] in [offsets]. */
    private fun measure(out: FloatArray, tone: SourceTone) {
        offsets.fill(0f)
        var i = 0
        for (y in 0 until grid.outTile) {
            val rowAt = y / outCell * cells
            for (x in 0 until grid.outTile) {
                var r = out[i].coerceIn(0f, 1f)
                var g = out[i + 1].coerceIn(0f, 1f)
                var b = out[i + 2].coerceIn(0f, 1f)
                if (tone.gray) {
                    val luma = 0.299f * r + 0.587f * g + 0.114f * b
                    r = luma
                    g = luma
                    b = luma
                }
                out[i] = r
                out[i + 1] = g
                out[i + 2] = b
                i += 3
                val at = (rowAt + x / outCell) * 3
                offsets[at] += r
                offsets[at + 1] += g
                offsets[at + 2] += b
            }
        }
        val scale = 1f / (outCell * outCell)
        for (c in offsets.indices) offsets[c] = tone.means[c] - offsets[c] * scale
    }

    companion object {
        // JPEG leaves a grey page's channels a few levels apart.
        private const val GRAY_TOLERANCE = 4

        /** Null when the overlap does not divide [grid]'s tile into whole cells. */
        fun of(grid: TileGrid): ColorMatch? =
            if (grid.pad > 0 && grid.tile % (2 * grid.pad) == 0 && grid.tile >= 4 * grid.pad) ColorMatch(grid) else null
    }
}
