package reikai.reader.upscale

import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import exh.util.defaultReaderType
import exh.util.mangaType
import okio.buffer
import okio.source
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.entry.withCustomInfo
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.manga.interactor.GetManga

/** Tells a downloaded chapter of a webtoon from one of a paged manga, for the automatic choice of a model. */
@Inject
class LongStripDetector(
    private val getManga: GetManga,
    private val getEntryCustomInfo: GetEntryCustomInfo,
) {

    suspend fun isLongStrip(download: Download, pages: List<UniFile>): Boolean {
        // Read again: the reading mode may have been set while the chapter waited in the queue.
        val manga = getManga.await(download.manga.id) ?: download.manga
        val edited = manga.withCustomInfo(getEntryCustomInfo.await(EntryId.Manga(manga.id)))
        return isLongStrip(
            mode = ReadingMode.fromPreference(manga.readingMode.toInt()),
            pageShapes = pages.asSequence().mapNotNull { page ->
                runCatching { page.openInputStream().source().buffer().use(ImageUtil::heightToWidth) }.getOrNull()
            },
            isTagged = defaultReaderType(edited.mangaType(download.source.name)) != null,
        )
    }

    companion object {
        /** A page this many times taller than wide is a piece of a strip; a page of a book is about 1.4 to 1.6. */
        private const val TALL_PAGE = 2f

        /**
         * A long strip [mode] chosen for the series settles it, then [pageShapes], each page's height to its width.
         * They count by their length on screen, so a short info card before the strips does not matter. Short pages
         * prove nothing, since some sites cut strips up: then a paged [mode] settles it, and last the series' tags.
         */
        fun isLongStrip(mode: ReadingMode, pageShapes: Sequence<Float>, isTagged: Boolean): Boolean {
            if (mode.type == ReadingMode.ViewerType.Webtoon) return true
            val (tall, short) = pageShapes.partition { it > TALL_PAGE }
            if (tall.sum() > short.sum()) return true
            return mode == ReadingMode.DEFAULT && isTagged
        }
    }
}
