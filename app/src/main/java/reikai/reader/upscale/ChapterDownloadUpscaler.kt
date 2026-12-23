package reikai.reader.upscale

import android.content.Context
import android.os.SystemClock
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadNotifier
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.storage.DiskUtil.NOMEDIA_FILE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import java.io.InputStream
import kotlin.coroutines.coroutineContext

/**
 * Post-download NPU upscaler for downloaded manga/webtoon chapters.
 *
 * Runs in the chapter's turn ([UpscaleTurns]), right before CBZ archiving or directory rename,
 * streaming each 2x upscaled page directly to disk (zero intermediate ByteBuffer or in-RAM byte
 * array) and reporting live page/tile progress to [DownloadNotifier] and [ImageEnhancer.status].
 */
object ChapterDownloadUpscaler {

    const val UPSCALED_MARKER_FILE = "reikai_upscaled.txt"

    /** Whether a chapter that has downloaded is to be upscaled: turned on, with an NPU and a model for it. */
    fun isOn(context: Context): Boolean {
        val enhancer = ImageEnhancer.from(context) ?: return false
        return enhancer.preferences.onDownload.get() && enhancer.isReadyForBatchUpscale()
    }

    suspend fun upscaleDownloadedChapter(
        context: Context,
        download: Download,
        tmpDir: UniFile,
        notifier: DownloadNotifier? = null,
    ) {
        val enhancer = ImageEnhancer.from(context) ?: return
        if (!enhancer.preferences.onDownload.get()) return

        if (!enhancer.isReadyForBatchUpscale()) {
            logcat(LogPriority.INFO) {
                "Auto-upscale download skipped for '${download.chapter.name}': NPU or model unavailable"
            }
            return
        }

        val doneStems = readCompletedStems(tmpDir).toMutableSet()

        val imageFiles = pagesIn(tmpDir)
            .sortedWith { a, b ->
                a.name.orEmpty().compareToCaseInsensitiveNaturalOrder(b.name.orEmpty())
            }

        if (imageFiles.isEmpty()) return

        // One model for the whole chapter, so its pages match even when the setting changes meanwhile.
        val model = enhancer.resolveDownloadModel { enhancer.stripDetector.isLongStrip(download) } ?: return
        val modelSpec = model.first
        val modelTag = modelSpec.shortTag

        val startedNs = System.nanoTime()
        var upscaledCount = 0
        var skippedCount = 0
        var finishedSummary: String? = null
        val notifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        download.upscaleProgress = 0
        enhancer.beginBatchChapter(
            chapterId = download.chapter.id,
            chapterName = download.chapter.name,
            totalPages = imageFiles.size,
            modelTag = modelTag,
        )

        try {
            for ((idx, file) in imageFiles.withIndex()) {
                coroutineContext.ensureActive()
                val name = file.name ?: continue
                val stem = stemOf(name)
                if (stem in doneStems) {
                    skippedCount++
                    continue
                }

                val pageStartPct = ((idx.toFloat() / imageFiles.size) * 100f).toInt().coerceIn(0, 99)
                download.upscaleProgress = pageStartPct
                enhancer.updateBatchPage(
                    chapterId = download.chapter.id,
                    chapterName = download.chapter.name,
                    pageIndex = idx,
                    totalPages = imageFiles.size,
                    modelTag = modelTag,
                )
                notifier?.onUpscaleProgress(
                    download = download,
                    pageIndex = idx,
                    totalPages = imageFiles.size,
                    doneTiles = 0,
                    totalTiles = 1,
                    modelTag = modelTag,
                    forceUpdate = true,
                )

                try {
                    var lastNotifyMs = 0L
                    var writtenTmpFile: UniFile? = null
                    var targetExt: String? = null

                    val result = enhancer.upscaleStreamToOutput(
                        chapterId = download.chapter.id,
                        chapterName = download.chapter.name,
                        pageIndex = idx,
                        totalPages = imageFiles.size,
                        model = model,
                        streamProvider = { runCatching { file.openInputStream() }.getOrNull() },
                        writeOutput = { ext, writer ->
                            val tmpName = "$stem.$ext.upscale.tmp"
                            tmpDir.findFile(tmpName)?.delete()
                            val tmpOut = tmpDir.createFile(tmpName) ?: return@upscaleStreamToOutput false
                            val ok = runCatching {
                                tmpOut.openOutputStream().buffered().use { out ->
                                    val compressed = writer(out)
                                    out.flush()
                                    compressed
                                }
                            }.getOrDefault(false)
                            if (ok && tmpOut.length() > 0L) {
                                writtenTmpFile = tmpOut
                                targetExt = ext
                                true
                            } else {
                                tmpOut.delete()
                                false
                            }
                        },
                        onTileProgress = { doneTiles, totalTiles ->
                            val pageFrac = if (totalTiles > 0) doneTiles.toFloat() / totalTiles.toFloat() else 0f
                            val pct = (((idx + pageFrac) / imageFiles.size) * 100f).toInt().coerceIn(1, 100)
                            download.upscaleProgress = pct
                            val now = SystemClock.elapsedRealtime()
                            if (notifier != null && (now - lastNotifyMs >= 450L || doneTiles == totalTiles)) {
                                lastNotifyMs = now
                                notifyScope.launch {
                                    runCatching {
                                        notifier.onUpscaleProgress(
                                            download = download,
                                            pageIndex = idx,
                                            totalPages = imageFiles.size,
                                            doneTiles = doneTiles,
                                            totalTiles = totalTiles,
                                            modelTag = modelTag,
                                            forceUpdate = false,
                                        )
                                    }
                                }
                            }
                        },
                    )

                    val tmpOut = writtenTmpFile
                    val ext = targetExt
                    if (result != null && tmpOut != null && ext != null && tmpOut.length() > 0L &&
                        replacePage(tmpDir, file, name, tmpOut, "$stem.$ext")
                    ) {
                        upscaledCount++
                        // Only a page really upscaled: the reader upscales the rest live.
                        doneStems.add(stem)
                        writeMarker(tmpDir, modelSpec.id, doneStems)
                    } else {
                        tmpOut?.delete()
                        skippedCount++
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    logcat(LogPriority.WARN, t) {
                        "Keeping original page $name in '${download.chapter.name}' after upscale error"
                    }
                    skippedCount++
                }
            }

            writeMarker(tmpDir, modelSpec.id, doneStems)
            val elapsedSec = "%.1f".format((System.nanoTime() - startedNs) / 1e9)
            val summary = "Auto-upscaled '${download.chapter.name}': $upscaledCount/${imageFiles.size} pages in ${elapsedSec}s"
            logcat(LogPriority.INFO) { "$summary (${modelSpec.id}, $skippedCount kept original)" }
            finishedSummary = summary
        } finally {
            enhancer.endBatchChapter(download.chapter.id, finishedSummary)
            download.upscaleProgress = null
            notifyScope.cancel()
        }
    }

    /** The page images in a chapter's folder, in no order. */
    fun pagesIn(dir: UniFile): List<UniFile> = dir.listFiles().orEmpty().filter { file ->
        val name = file.name.orEmpty()
        file.isFile &&
            name !in NON_IMAGE_FILES &&
            !name.endsWith(".tmp") &&
            ImageUtil.isImage(name) { file.openInputStream() }
    }

    /** A page file's name without its folder or extension, as [UPSCALED_MARKER_FILE] lists it. */
    fun stemOf(name: String): String = name.substringAfterLast('/').substringBeforeLast('.')

    /**
     * The pages [UPSCALED_MARKER_FILE] lists as upscaled. One an older build wrote lists the pages that
     * failed too, which the reader then leaves as they are.
     */
    fun upscaledStems(marker: InputStream): Set<String> =
        marker.bufferedReader().useLines { lines ->
            lines.map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("model=") }
                .toSet()
        }

    private fun readCompletedStems(tmpDir: UniFile): Set<String> {
        val marker = tmpDir.findFile(UPSCALED_MARKER_FILE) ?: return emptySet()
        return runCatching { marker.openInputStream().use(::upscaledStems) }.getOrDefault(emptySet())
    }

    /**
     * Puts [upscaled] in place of [original], named [name], as [targetName]. The original is set aside first
     * and only deleted once the upscaled page is in, so a failed rename keeps the page rather than losing it.
     */
    private fun replacePage(
        tmpDir: UniFile,
        original: UniFile,
        name: String,
        upscaled: UniFile,
        targetName: String,
    ): Boolean {
        val asideName = "$name.original.tmp"
        tmpDir.findFile(asideName)?.delete()
        if (!original.renameTo(asideName)) {
            logcat(LogPriority.WARN) { "Could not set aside page $name for its upscaled copy" }
            return false
        }
        if (targetName != name) {
            tmpDir.findFile(targetName)?.delete()
        }
        if (upscaled.renameTo(targetName)) {
            tmpDir.findFile(asideName)?.delete()
            return true
        }
        logcat(LogPriority.WARN) { "Rename failed for upscaled page $targetName; keeping the original" }
        tmpDir.findFile(asideName)?.renameTo(name)
        return false
    }

    private fun writeMarker(tmpDir: UniFile, modelId: String, doneStems: Set<String>) {
        runCatching {
            tmpDir.findFile(UPSCALED_MARKER_FILE)?.delete()
            // None upscaled: no marker, or the reader would take the chapter for done.
            if (doneStems.isEmpty()) return
            val marker = tmpDir.createFile(UPSCALED_MARKER_FILE) ?: return
            marker.openOutputStream().bufferedWriter().use { writer ->
                writer.appendLine("model=$modelId")
                for (stem in doneStems.sorted()) {
                    writer.appendLine(stem)
                }
            }
        }
    }

    private val NON_IMAGE_FILES = setOf(
        COMIC_INFO_FILE,
        NOMEDIA_FILE,
        UPSCALED_MARKER_FILE,
    )
}
