package reikai.reader.upscale

import android.content.Context
import android.graphics.Bitmap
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

/**
 * Persistent LRU disk cache for upscaled reader pages.
 *
 * Uses WebP (quality 95) for images within WebP's 16,383 px dimension limit and automatically
 * switches to high-quality JPEG (quality 96) for ultra-tall webtoon strips (up to 65,535 px).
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

    /**
     * Encodes [rgbaBuffer] (`width * height * 4` RGBA8888) and commits it into the LRU disk cache.
     *
     * Skips creating a duplicate large [Bitmap] for ultra-tall strips (> 20 MP) so live reading
     * never spikes memory alongside WebGPU's own texture buffer (use Auto-upscale on download to
     * persist full-length strips permanently on disk with zero extra buffer copy).
     */
    fun putRgba(key: String, rgbaBuffer: ByteBuffer, width: Int, height: Int): File? {
        if (width.toLong() * height.toLong() > MAX_LIVE_CACHE_PIXELS) {
            return null
        }
        var editor: DiskLruCache.Editor? = null
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val dup = rgbaBuffer.duplicate()
            dup.rewind()
            bitmap.copyPixelsFromBuffer(dup)

            val cache = openCache()
            editor = cache.edit(key) ?: return null

            val format = chooseFormat(width, height)
            val quality = if (format == Bitmap.CompressFormat.JPEG) 96 else 95

            val ok = editor.newOutputStream(0).buffered().use { out ->
                bitmap.compress(format, quality, out)
            }
            if (ok) {
                editor.commit()
                cache.flush()
                File(cache.directory, "$key.0").takeIf { it.exists() }
            } else {
                editor.abort()
                null
            }
        } catch (e: OutOfMemoryError) {
            logcat(LogPriority.WARN) { "OOM while encoding upscaled image ${width}x${height} to cache" }
            runCatching { editor?.abortUnlessCommitted() }
            null
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Failed to persist upscaled image $key" }
            runCatching { editor?.abortUnlessCommitted() }
            null
        } finally {
            bitmap?.recycle()
        }
    }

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
        private const val MAX_LIVE_CACHE_PIXELS = 20_000_000L
        private const val WEBP_MAX_DIM = 16_383
        private val HEX = "0123456789abcdef".toCharArray()
    }
}
