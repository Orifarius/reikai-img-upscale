package reikai.reader.upscale

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.random.Random

/**
 * The tiling, run with a stand-in model that scales each input tile by nearest neighbour: the result has to
 * be the nearest-neighbour scale of the whole image, so any seam, offset or edge slip shows as a mismatch.
 */
class UpscaleTilingTest {

    /** The shipped models' geometry, and a small tile that makes many tiles of a small image. */
    private val shipped = Triple(256, 8, 2)
    private val small = Triple(16, 3, 2)

    @Test
    fun `tiled output equals the image scaled whole, at every awkward size`() {
        val sizes = listOf(
            1 to 1, // one pixel
            100 to 37, // below one tile
            240 to 240, // exactly one stride
            480 to 240, // exact multiples of the stride
            241 to 483, // odd, one past a stride
            481 to 239, // one short of a stride
            300 to 2500, // a tall strip
        )
        for ((w, h) in sizes) {
            val src = noise(w, h, seed = w * 31 + h)
            assertRgba(grid(w, h, shipped), src, "$w x $h")
            assertArgb(grid(w, h, shipped), src, "$w x $h (bitmap)")
        }
        for ((w, h) in listOf(53 to 71, 13 to 10, 10 to 13)) {
            assertRgba(grid(w, h, small), noise(w, h, seed = w + h), "$w x $h, small tiles")
        }
    }

    @Test
    fun `flat tiles skip the model and still match where the colour is exact`() {
        // A white page with a noisy panel: most tiles are flat, the panel's are not.
        val (w, h) = 700 to 900
        val src = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        val rnd = Random(7)
        for (y in 300 until 520) for (x in 100 until 430) src[y * w + x] = opaque(rnd.nextInt())
        val grid = grid(w, h, shipped)
        var modelCalls = 0
        val out = runRgba(grid, src) { modelCalls++ }
        assertArrayEquals(nearestRgba(src, w, h, grid.scale), out.array())
        assertTrue(modelCalls in 1 until grid.count, "model ran on $modelCalls of ${grid.count} tiles")
    }

    @Test
    fun `a nearly flat tile becomes its midpoint colour`() {
        // Every channel within 2 of the others: the tile is filled, not copied, so it differs by up to 1.
        val (w, h) = 50 to 50
        val src = IntArray(w * h) { i -> opaque(if (i % 2 == 0) 0x101010 else 0x121212) }
        val out = runRgba(grid(w, h, shipped), src) { error("a flat tile went to the model") }
        val bytes = out.array()
        for (i in bytes.indices step 4) assertEquals(0x11, bytes[i].toInt() and 0xFF)
    }

    @Test
    fun `an int8 model round-trips through its quantization`() {
        val (w, h) = 241 to 300
        val src = noise(w, h, seed = 5)
        val grid = grid(w, h, shipped)
        val out = ByteBuffer.allocate(grid.outWidth * grid.outHeight * 4)
        val input = ByteArray(grid.tile * grid.tile * 3)
        // Scale 1/255 with zero point -128 maps 0..255 onto -128..127 exactly, and back.
        val scale = 1f / 255f
        assertTrue(
            grid.runTiles(
                band = IntArray(grid.width * min(grid.tile, grid.height)),
                work = object : SourceWork(grid, src) {
                    override fun flat(region: TileRegion, rgb: Int) = grid.fill(region, rgb, out)
                    override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) {
                        grid.packInt8(band, bandY0, bandRows, region, scale, -128, input)
                        grid.unpackInt8(nearest(grid, input), region, scale, -128, out)
                    }
                },
                isCancelled = { false },
            ),
        )
        assertArrayEquals(nearestRgba(src, w, h, grid.scale), out.array())
    }

    @Test
    fun `kept parts cover the output once, and rows report in order`() {
        val grid = grid(481, 1000, shipped)
        val covered = IntArray(grid.outWidth * grid.outHeight)
        for (row in 0 until grid.rows) for (column in 0 until grid.columns) {
            val r = grid.region(column, row)
            for (y in r.outY until r.outY + r.keepH) for (x in r.outX until r.outX + r.keepW) covered[y * grid.outWidth + x]++
        }
        assertTrue(covered.all { it == 1 }, "an output pixel is kept by none or several tiles")

        val rowsDone = mutableListOf<Int>()
        var tiles = 0
        val src = noise(grid.width, grid.height, seed = 3)
        val completed = grid.runTiles(
            band = IntArray(grid.width * min(grid.tile, grid.height)),
            work = object : SourceWork(grid, src) {
                override fun flat(region: TileRegion, rgb: Int) = Unit
                override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) = Unit
                override fun rowDone(row: Int) {
                    rowsDone += grid.outRowsDone(row)
                }
            },
            isCancelled = { false },
            onTile = { done, total ->
                tiles = done
                assertEquals(grid.count, total)
            },
        )
        assertTrue(completed)
        assertEquals(grid.count, tiles)
        assertEquals(grid.outHeight, rowsDone.last())
        assertEquals(rowsDone.sorted().distinct(), rowsDone, "rows must finish top to bottom")
    }

    @Test
    fun `a cancel stops the run`() {
        val grid = grid(600, 600, shipped)
        var calls = 0
        val src = noise(grid.width, grid.height, seed = 9)
        val completed = grid.runTiles(
            band = IntArray(grid.width * min(grid.tile, grid.height)),
            work = object : SourceWork(grid, src) {
                override fun flat(region: TileRegion, rgb: Int) = Unit
                override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) {
                    calls++
                }
            },
            isCancelled = { calls >= 2 },
        )
        assertFalse(completed)
        assertEquals(2, calls)
    }

    private fun grid(w: Int, h: Int, geometry: Triple<Int, Int, Int>) =
        TileGrid(w, h, tile = geometry.first, pad = geometry.second, scale = geometry.third)

    private fun assertRgba(grid: TileGrid, src: IntArray, case: String) =
        assertArrayEquals(nearestRgba(src, grid.width, grid.height, grid.scale), runRgba(grid, src).array(), case)

    private fun assertArgb(grid: TileGrid, src: IntArray, case: String) {
        // As a bitmap takes them: each kept part set at its place, keepW pixels to a row.
        val image = IntArray(grid.outWidth * grid.outHeight)
        val scratch = IntArray(grid.outTile * grid.outTile)
        val input = FloatArray(grid.tile * grid.tile * 3)
        fun TileRegion.set() {
            for (row in 0 until keepH) System.arraycopy(scratch, row * keepW, image, (outY + row) * grid.outWidth + outX, keepW)
        }
        val completed = grid.runTiles(
            band = IntArray(grid.width * min(grid.tile, grid.height)),
            work = object : SourceWork(grid, src) {
                override fun flat(region: TileRegion, rgb: Int) {
                    fill(region, rgb, scratch)
                    region.set()
                }
                override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) {
                    grid.packFloat(band, bandY0, bandRows, region, input)
                    grid.unpackFloat(nearest(grid, input), region, scratch)
                    region.set()
                }
            },
            isCancelled = { false },
        )
        assertTrue(completed, case)
        val expected = IntArray(image.size) { i ->
            src[(i / grid.outWidth / grid.scale) * grid.width + (i % grid.outWidth) / grid.scale]
        }
        assertArrayEquals(expected, image, case)
    }

    private fun runRgba(grid: TileGrid, src: IntArray, onModel: () -> Unit = {}): ByteBuffer {
        val out = ByteBuffer.allocate(grid.outWidth * grid.outHeight * 4)
        val input = FloatArray(grid.tile * grid.tile * 3)
        assertTrue(
            grid.runTiles(
                band = IntArray(grid.width * min(grid.tile, grid.height)),
                work = object : SourceWork(grid, src) {
                    override fun flat(region: TileRegion, rgb: Int) = grid.fill(region, rgb, out)
                    override fun tile(region: TileRegion, band: IntArray, bandY0: Int, bandRows: Int) {
                        onModel()
                        grid.packFloat(band, bandY0, bandRows, region, input)
                        grid.unpackFloat(nearest(grid, input), region, out)
                    }
                },
                isCancelled = { false },
            ),
        )
        return out
    }

    /** Reads bands straight from [src], as Bitmap.getPixels would. */
    private abstract class SourceWork(private val grid: TileGrid, private val src: IntArray) : TileWork {
        override fun readBand(band: IntArray, y0: Int, rows: Int) =
            System.arraycopy(src, y0 * grid.width, band, 0, rows * grid.width)
    }

    /** The stand-in model: its input tile scaled by nearest neighbour, RGB in and out. */
    private fun nearest(grid: TileGrid, input: FloatArray): FloatArray {
        val out = FloatArray(grid.outTile * grid.outTile * 3)
        nearestInto(grid) { from, to -> for (c in 0..2) out[to + c] = input[from + c] }
        return out
    }

    private fun nearest(grid: TileGrid, input: ByteArray): ByteArray {
        val out = ByteArray(grid.outTile * grid.outTile * 3)
        nearestInto(grid) { from, to -> for (c in 0..2) out[to + c] = input[from + c] }
        return out
    }

    private inline fun nearestInto(grid: TileGrid, copy: (from: Int, to: Int) -> Unit) {
        for (oy in 0 until grid.outTile) {
            for (ox in 0 until grid.outTile) {
                copy(((oy / grid.scale) * grid.tile + ox / grid.scale) * 3, (oy * grid.outTile + ox) * 3)
            }
        }
    }

    private fun nearestRgba(src: IntArray, w: Int, h: Int, scale: Int): ByteArray {
        val outW = w * scale
        val out = ByteArray(outW * h * scale * 4)
        for (y in 0 until h * scale) {
            for (x in 0 until outW) {
                val px = src[(y / scale) * w + x / scale]
                val i = (y * outW + x) * 4
                out[i] = (px ushr 16).toByte()
                out[i + 1] = (px ushr 8).toByte()
                out[i + 2] = px.toByte()
                out[i + 3] = 0xFF.toByte()
            }
        }
        return out
    }

    private fun noise(w: Int, h: Int, seed: Int): IntArray {
        val rnd = Random(seed)
        return IntArray(w * h) { opaque(rnd.nextInt()) }
    }

    private fun opaque(rgb: Int) = rgb or (0xFF shl 24)
}
