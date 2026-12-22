package reikai.reader.upscale

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * The colour match, run as the backend runs it on a stand-in model: nearest-neighbour 2x with a fault added
 * to its output. With the fault corrected the result is the nearest-neighbour scale of the source again.
 */
class ColorMatchTest {

    @Test
    fun `a constant colour shift is taken out, at tile seams and image edges too`() {
        for ((w, h) in listOf(700 to 500, 241 to 483, 90 to 40)) {
            val src = smooth(w, h)
            val shift = floatArrayOf(-3f, -1f, 2f)
            val worst = worstError(src, w, h, run(src, w, h) { _, c, v -> v + shift[c] / 255f })
            assertTrue(worst <= 1, "$w x $h is off by $worst levels")
        }
    }

    @Test
    fun `a shift that changes across the page is taken out`() {
        val (w, h) = 700 to 500
        val src = smooth(w, h)
        // As a tile sees it: from nothing at its left to 6 levels at its right, so tiles disagree at seams.
        val out = run(src, w, h) { i, _, v -> v + (i % 512) / 512f * 6f / 255f }
        val worst = worstError(src, w, h, out)
        assertTrue(worst <= 1, "off by $worst levels")
    }

    @Test
    fun `an exact output stays as it is`() {
        val (w, h) = 481 to 300
        val src = IntArray(w * h) { opaque((it * 2654435761L ushr 7).toInt()) }
        assertEquals(0, worstError(src, w, h, run(src, w, h) { _, _, v -> v }))
    }

    @Test
    fun `detail the model adds is kept`() {
        val (w, h) = 300 to 300
        val src = IntArray(w * h) { opaque(0x808080 or (it % 2 * 8)) }
        // One output pixel of each source pixel's four lighter, one darker: no change on average.
        val out = run(src, w, h) { i, _, v ->
            when ((i / 512 % 2) * 2 + i % 2) {
                0 -> v + 20f / 255f
                3 -> v - 20f / 255f
                else -> v
            }
        }
        val at = (100 * 2 * w * 2 + 100 * 2) * 4
        assertEquals(0x80 + 20, out[at].toInt() and 0xFF)
        assertEquals(0x80 - 20, out[at + (w * 2 + 1) * 4].toInt() and 0xFF)
    }

    @Test
    fun `a grey page comes out grey, a coloured one keeps its colour`() {
        val (w, h) = 300 to 300
        val tint: (Int, Int, Float) -> Float = { i, c, v -> v + (if (c == i % 3) 0.1f else 0f) }
        val grey = IntArray(w * h) { opaque((it % 200 + 20) * 0x010101) }
        run(grey, w, h, tint).let { out ->
            for (i in out.indices step 4) assertTrue(out[i] == out[i + 1] && out[i + 1] == out[i + 2], "tint at byte $i")
        }
        val red = IntArray(w * h) { opaque(0xC02020 + it % 16) }
        val out = run(red, w, h) { _, _, v -> v }
        assertTrue((out[0].toInt() and 0xFF) - (out[1].toInt() and 0xFF) > 100)
    }

    @Test
    fun `an int8 output is corrected through floats`() {
        val scale = 1f / 255f
        val floats = FloatArray(4)
        dequantize(byteArrayOf(-128, 0, 1, 127), scale, -128, floats)
        assertArrayEquals(floatArrayOf(0f, 128f / 255f, 129f / 255f, 1f), floats, 1e-6f)
    }

    @Test
    fun `a tile the overlap does not divide is left alone`() {
        assertNull(ColorMatch.of(TileGrid(100, 100, tile = 256, pad = 0, scale = 2)))
        assertNull(ColorMatch.of(TileGrid(100, 100, tile = 256, pad = 10, scale = 2)))
    }

    /** [src] through the tiling, the stand-in model with [fault] (output pixel index, channel, value), and the match. */
    private fun run(src: IntArray, w: Int, h: Int, fault: (Int, Int, Float) -> Float): ByteArray {
        val grid = TileGrid(w, h, tile = 256, pad = 8, scale = 2)
        val match = checkNotNull(ColorMatch.of(grid))
        val out = ByteBuffer.allocate(grid.outWidth * grid.outHeight * 4)
        val input = FloatArray(grid.tile * grid.tile * 3)
        val work = object : TileWork {
            override fun readBand(band: IntArray, y0: Int, rows: Int) = System.arraycopy(src, y0 * w, band, 0, rows * w)
            override fun flat(region: TileRegion, rgb: Int) = grid.fill(region, rgb, out)
            override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) {
                grid.packFloat(band, bandY0, bandRows, region, input)
                val tone = match.source(band, bandY0, bandRows, region)
                val model = FloatArray(grid.outTile * grid.outTile * 3) { at ->
                    val i = at / 3
                    val from = (i / grid.outTile / 2 * grid.tile + i % grid.outTile / 2) * 3 + at % 3
                    fault(i, at % 3, input[from])
                }
                match.apply(model, tone, region)
                grid.unpackFloat(model, region, out)
            }
        }
        assertTrue(grid.runTiles(IntArray(w * min(grid.tile, h)), work, isCancelled = { false }))
        return out.array()
    }

    private fun worstError(src: IntArray, w: Int, h: Int, out: ByteArray): Int {
        var worst = 0
        for (y in 0 until h * 2) for (x in 0 until w * 2) {
            val px = src[y / 2 * w + x / 2]
            for (c in 0..2) {
                val got = out[(y * w * 2 + x) * 4 + c].toInt() and 0xFF
                worst = maxOf(worst, abs(got - ((px ushr (16 - 8 * c)) and 0xFF)))
            }
        }
        return worst
    }

    /** Soft waves of colour, clear of 0 and 255, where a shift would be clipped. */
    private fun smooth(w: Int, h: Int) = IntArray(w * h) { i ->
        val x = i % w
        val y = i / w
        val r = (128 + 90 * sin(x / 60f)).toInt()
        val g = (128 + 90 * sin(y / 45f)).toInt()
        val b = (128 + 90 * sin((x + y) / 80f)).toInt()
        opaque((r shl 16) or (g shl 8) or b)
    }

    private fun opaque(rgb: Int) = rgb or (0xFF shl 24)
}
