package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import mihon.core.archive.ArchiveReader
import reikai.reader.upscale.ChapterDownloadUpscaler // RU
import tachiyomi.core.common.util.system.ImageUtil

/**
 * Loader used to load a chapter from an archive file.
 */
internal class ArchivePageLoader(private val reader: ArchiveReader) : PageLoader() {
    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> = reader.useEntries { entries ->
        val allEntries = entries.toList() // RU
        // RU: the pages the download upscaled; one that failed there is upscaled live
        val upscaled = allEntries.firstOrNull {
            it.isFile && it.name.substringAfterLast('/') == ChapterDownloadUpscaler.UPSCALED_MARKER_FILE
        }?.let { marker ->
            runCatching { reader.getInputStream(marker.name)?.use(ChapterDownloadUpscaler::upscaledStems) }.getOrNull()
        }.orEmpty()
        allEntries
            .filter { it.isFile && ImageUtil.isImage(it.name) { reader.getInputStream(it.name)!! } }
            .sortedWith { f1, f2 -> f1.name.compareToCaseInsensitiveNaturalOrder(f2.name) }
            .mapIndexed { i, entry ->
                ReaderPage(i).apply {
                    stream = { reader.getInputStream(entry.name)!! }
                    status = Page.State.Ready
                    isPreUpscaled = ChapterDownloadUpscaler.stemOf(entry.name) in upscaled // RU
                }
            }
            .toList()
    }

    override suspend fun loadPage(page: ReaderPage) {
        check(!isRecycled)
    }

    override fun recycle() {
        super.recycle()
        reader.close()
    }
}
