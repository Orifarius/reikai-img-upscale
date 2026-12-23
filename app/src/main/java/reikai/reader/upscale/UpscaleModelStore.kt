package reikai.reader.upscale

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * Manages externally supplied `.tflite` upscaling models in [Context.getNoBackupFilesDir].
 *
 * Models arrive either from:
 * 1. User import via the Android document picker (Settings / Reader Filters tab), or
 * 2. Optional local-only build-time staging (`assets/upscale_models/` `.tflite` files via `-PtensorG5ModelsDir`).
 */
@Inject
@SingleIn(AppScope::class)
class UpscaleModelStore(
    private val context: Context,
) {
    private val lock = Any()
    private val modelsDir: File
        get() = File(context.noBackupFilesDir, DIR_NAME).apply { mkdirs() }

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Volatile
    private var assetsExtracted = false

    /**
     * Ensures any locally staged APK asset models (if present in this build) are extracted to
     * [modelsDir] so LiteRT can mmap them by filesystem path.
     */
    fun ensureStagedAssetsExtracted() {
        if (assetsExtracted) return
        synchronized(lock) {
            if (assetsExtracted) return
            try {
                val assetList = context.assets.list(DIR_NAME).orEmpty()
                val dir = modelsDir
                // Remove retired built-in test models from earlier dev builds (keeps user custom models intact)
                if (assetList.isNotEmpty()) {
                    for (retired in BuiltInUpscaleModels.RETIRED_FILENAMES) {
                        val stale = File(dir, retired)
                        if (stale.exists() && retired !in assetList) {
                            stale.delete()
                        }
                    }
                }
                val apkUpdateTime = runCatching {
                    context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                }.getOrDefault(0L)
                for (name in assetList) {
                    if (!name.endsWith(".tflite", ignoreCase = true)) continue
                    val target = File(dir, name)
                    val assetPath = "$DIR_NAME/$name"
                    val expectedLen = runCatching {
                        context.assets.openFd(assetPath).use { it.length }
                    }.getOrDefault(-1L)
                    if (target.exists() &&
                        expectedLen > 0 &&
                        target.length() == expectedLen &&
                        target.lastModified() >= apkUpdateTime
                    ) {
                        continue
                    }
                    val tmp = File(dir, "$name.tmp")
                    try {
                        context.assets.open(assetPath).use { input ->
                            tmp.outputStream().use { output -> input.copyTo(output) }
                        }
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    } catch (e: Exception) {
                        tmp.delete()
                        logcat(LogPriority.WARN, e) { "Failed to extract staged model $name" }
                    }
                }
            } catch (e: Exception) {
                logcat(LogPriority.DEBUG, e) { "No staged upscale models in APK assets" }
            } finally {
                assetsExtracted = true
            }
        }
    }

    /**
     * Returns all known models (built-in catalog + any custom `.tflite` files in [modelsDir])
     * paired with their installed [File] if present on disk.
     */
    fun listModels(): List<Pair<UpscaleModelSpec, File?>> {
        ensureStagedAssetsExtracted()
        synchronized(lock) {
            val dir = modelsDir
            val present = dir.listFiles { f -> f.isFile && f.extension.equals("tflite", ignoreCase = true) }
                .orEmpty()
                .associateBy { it.name.lowercase() }

            val builtIns = BuiltInUpscaleModels.ALL.map { spec ->
                spec to present[spec.fileName.lowercase()]
            }
            val builtInNames = BuiltInUpscaleModels.ALL.mapTo(HashSet()) { it.fileName.lowercase() }
            val customs = present.values
                .filter { it.name.lowercase() !in builtInNames }
                .sortedBy { it.name.lowercase() }
                .map { file -> customSpecFor(file) to file }

            return builtIns + customs
        }
    }

    fun listInstalledModels(): List<Pair<UpscaleModelSpec, File>> =
        listModels().mapNotNull { (spec, file) -> file?.let { spec to it } }

    /** The first of [ids] that is installed, else whatever is. */
    fun resolveModel(vararg ids: String): Pair<UpscaleModelSpec, File>? {
        val installed = listInstalledModels()
        return ids.firstNotNullOfOrNull { id -> installed.find { it.first.id == id } } ?: installed.firstOrNull()
    }

    /**
     * Imports a user-selected `.tflite` file into [modelsDir], validating the TFLite FlatBuffer
     * header before committing. Returns the resolved [UpscaleModelSpec].
     */
    suspend fun importModel(uri: Uri): UpscaleModelSpec = withIOContext {
        ensureStagedAssetsExtracted()
        val resolver = context.contentResolver
        val rawName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "custom_model.tflite"

        val safeName = sanitizeFileName(rawName)
        require(safeName.endsWith(".tflite", ignoreCase = true)) {
            "Expected a .tflite model file, got: $rawName"
        }

        val dir = modelsDir
        val tmp = File(dir, "$safeName.import.tmp")
        try {
            resolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(8)
                val headerRead = input.read(header)
                require(headerRead >= 8 && isTfliteHeader(header)) {
                    "$rawName is not a valid TFLite FlatBuffer model"
                }
                tmp.outputStream().use { output ->
                    output.write(header, 0, headerRead)
                    var total = headerRead.toLong()
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_MODEL_BYTES) {
                            "$rawName exceeds maximum model size (${MAX_MODEL_BYTES / (1024 * 1024)} MB)"
                        }
                        output.write(buf, 0, n)
                    }
                }
            } ?: throw IllegalArgumentException("Cannot open $rawName")

            synchronized(lock) {
                val target = File(dir, safeName)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                _revision.value++
                BuiltInUpscaleModels.findByFileName(safeName) ?: customSpecFor(target)
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    fun deleteModel(spec: UpscaleModelSpec): Boolean {
        synchronized(lock) {
            val file = File(modelsDir, spec.fileName)
            val deleted = file.delete()
            if (deleted) {
                _revision.value++
            }
            return deleted
        }
    }

    private fun customSpecFor(file: File): UpscaleModelSpec {
        val stem = file.nameWithoutExtension
        return UpscaleModelSpec(
            id = "custom_${file.name}",
            displayName = stem,
            shortTag = stem.take(10),
            subtitle = "Custom TFLite · ${(file.length() / 1024)} KB",
            fileName = file.name,
            tileSize = 256,
            pad = 8,
            scale = 2,
            ioType = UpscaleIoType.FLOAT32,
            matchColor = true, // Unknown model: its colours may drift.
            isCustom = true,
        )
    }

    private fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trimStart('.')
        return base.ifEmpty { "custom_model.tflite" }
    }

    private fun isTfliteHeader(header: ByteArray): Boolean {
        // Standard TFLite FlatBuffers file identifier at bytes 4..7 is "TFL3"
        return header.size >= 8 &&
            header[4] == 'T'.code.toByte() &&
            header[5] == 'F'.code.toByte() &&
            header[6] == 'L'.code.toByte() &&
            header[7] == '3'.code.toByte()
    }

    companion object {
        private const val DIR_NAME = "upscale_models"
        private const val MAX_MODEL_BYTES = 128L * 1024 * 1024
    }
}
