package reikai.reader.upscale

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.text.format.Formatter
import com.jakewharton.disklrucache.DiskLruCache
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.storage.DiskUtil
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.min

/**
 * Persistent LRU disk cache for upscaled reader pages.
 *
 * An image up to [MAX_SINGLE_PIXELS] is one file: WebP (quality 95) within WebP's 16,383 px limit, else
 * JPEG (quality 96). A bigger one, a tall webtoon strip, is cut into slices of [SLICE_ROWS] rows, each
 * an entry of its own, with a small manifest entry written last: encoding a slice at a time needs a
 * bitmap of one slice, not of the whole strip, beside the strip's own buffer.
 */
@Inject
@SingleIn(AppScope::class)
class ImageEnhancementCache(
    private val context: Context,
) {
    private val lock = Any()
    private val cacheDir = File(context.cacheDir, CACHE_DIR_NAME)

    @Volatile
    private var diskCache: DiskLruCache? = null

    private fun openCache(): DiskLruCache {
        diskCache?.let { if (!it.isClosed) return it }
        return synchronized(lock) {
            diskCache?.takeIf { !it.isClosed } ?: DiskLruCache.open(
                cacheDir,
                APP_VERSION,
                VALUE_COUNT,
                MAX_CACHE_BYTES,
            ).also { diskCache = it }
        }
    }

    val readableSize: String
        get() = Formatter.formatFileSize(context, DiskUtil.getDirectorySize(cacheDir))

    fun cacheKey(sourceKey: String, modelId: String, modelBytes: Long): String {
        val raw = "v$APP_VERSION|$modelId|$modelBytes|$sourceKey"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return buildString(digest.size * 2) {
            for (b in digest) {
                val i = b.toInt() and 0xFF
                append(HEX[i ushr 4])
                append(HEX[i and 0x0F])
            }
        }
    }

    /**
     * Returns the cached image file on disk if present and tracked by [DiskLruCache], or null.
     */
    fun getFile(key: String): File? {
        return try {
            val cache = openCache()
            val present = cache.get(key)?.use { true } ?: false
            if (!present) return null
            val file = File(cache.directory, "$key.0")
            file.takeIf { it.exists() && it.length() > 0L }
        } catch (e: IOException) {
            logcat(LogPriority.WARN, e) { "Upscale cache read failed for $key" }
            null
        }
    }

    /** A strip cached as slices: [slices] top to bottom, each [SLICE_ROWS] rows but the last. */
    class Sliced(val width: Int, val height: Int, val slices: List<File>)

    /** The slices of [key], or null unless the manifest and every slice are still in the cache. */
    fun getSliced(key: String): Sliced? {
        return try {
            val cache = openCache()
            val manifest = cache.get(manifestKey(key))?.use { it.getString(0) } ?: return null
            val (width, height, count) = manifest.trim().split(' ').map(String::toInt)
            val slices = (0 until count).map { i ->
                val sliceKey = sliceKey(key, i)
                cache.get(sliceKey)?.close() ?: return null
                File(cache.directory, "$sliceKey.0").takeIf { it.length() > 0L } ?: return null
            }
            Sliced(width, height, slices)
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Upscale cache read failed for $key" }
            null
        }
    }

    /**
     * [sliced] decoded into one direct RGBA buffer, as the upscaler hands its output on, or null if a slice
     * is unreadable or not the size its place needs.
     */
    fun readSliced(sliced: Sliced): ByteBuffer? {
        val rowBytes = sliced.width * 4
        val out = ByteBuffer.allocateDirect(rowBytes * sliced.height)
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        for ((i, file) in sliced.slices.withIndex()) {
            val rows = min(SLICE_ROWS, sliced.height - i * SLICE_ROWS)
            val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return null
            try {
                if (bitmap.width != sliced.width || bitmap.height != rows) return null
                bitmap.copyPixelsToBuffer(out.duplicate().apply { position(i * SLICE_ROWS * rowBytes) })
            } finally {
                bitmap.recycle()
            }
        }
        return out.apply { clear() }
    }

    /** Encodes [rgbaBuffer] (`width * height * 4` RGBA8888) into the cache, whole or in slices. */
    fun putRgba(key: String, rgbaBuffer: ByteBuffer, width: Int, height: Int) {
        try {
            if (width.toLong() * height <= MAX_SINGLE_PIXELS) {
                val _ = putRows(key, rgbaBuffer, width, 0, height)
            } else {
                putSlices(key, rgbaBuffer, width, height)
            }
            openCache().flush()
        } catch (e: OutOfMemoryError) {
            logcat(LogPriority.WARN) { "OOM while encoding upscaled image ${width}x$height to cache" }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to persist upscaled image $key" }
        }
    }

    private fun putSlices(key: String, rgbaBuffer: ByteBuffer, width: Int, height: Int) {
        val count = (height + SLICE_ROWS - 1) / SLICE_ROWS
        for (i in 0 until count) {
            val y0 = i * SLICE_ROWS
            if (!putRows(sliceKey(key, i), rgbaBuffer, width, y0, min(SLICE_ROWS, height - y0))) return
        }
        // Last, so a manifest means every slice was written.
        val editor = openCache().edit(manifestKey(key)) ?: return
        try {
            editor.set(0, "$width $height $count")
            editor.commit()
        } finally {
            editor.abortUnlessCommitted()
        }
    }

    /** Rows [y0] until [y0] + [rows] of [rgbaBuffer] as the entry [key]; false when not written. */
    private fun putRows(key: String, rgbaBuffer: ByteBuffer, width: Int, y0: Int, rows: Int): Boolean {
        val editor = openCache().edit(key) ?: return false
        val bitmap = Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888)
        try {
            bitmap.copyPixelsFromBuffer(rgbaBuffer.duplicate().apply { clear().position(y0 * width * 4) })
            val format = chooseFormat(width, rows)
            val quality = if (format == Bitmap.CompressFormat.JPEG) 96 else 95
            val ok = editor.newOutputStream(0).buffered().use { bitmap.compress(format, quality, it) }
            if (ok) editor.commit()
            return ok
        } finally {
            editor.abortUnlessCommitted()
            bitmap.recycle()
        }
    }

    private fun sliceKey(key: String, index: Int) = "${key}_s$index"

    private fun manifestKey(key: String) = "${key}_m"

    fun clear() {
        synchronized(lock) {
            try {
                diskCache?.delete()
            } catch (e: IOException) {
                logcat(LogPriority.WARN, e) { "Failed to clear upscale cache" }
            } finally {
                diskCache = null
            }
        }
    }

    private fun chooseFormat(width: Int, height: Int): Bitmap.CompressFormat {
        // WebP caps both dimensions at 16,383 px; tall webtoon strips can easily exceed 20,000 px at 2x.
        if (width > WEBP_MAX_DIM || height > WEBP_MAX_DIM) {
            return Bitmap.CompressFormat.JPEG
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
    }

    companion object {
        private const val CACHE_DIR_NAME = "upscale_disk_cache"
        private const val APP_VERSION = 1
        private const val VALUE_COUNT = 1
        private const val MAX_CACHE_BYTES = 512L * 1024 * 1024
        private const val MAX_SINGLE_PIXELS = 20_000_000L
        private const val SLICE_ROWS = 4096
        private const val WEBP_MAX_DIM = 16_383
        private val HEX = "0123456789abcdef".toCharArray()
    }
}
