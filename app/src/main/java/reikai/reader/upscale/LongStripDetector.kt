package reikai.reader.upscale

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.model.readingMode
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import exh.util.defaultReaderType
import exh.util.mangaType
import okio.buffer
import okio.source
import reikai.domain.entry.EntryId
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.entry.withCustomInfo
import tachiyomi.core.common.preference.minusAssign
import tachiyomi.core.common.preference.plusAssign
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga

/**
 * Tells webtoons from paged manga by the pages of downloaded chapters: for the automatic choice of a model, and
 * for auto webtoon mode, which otherwise knows a series only by its tags and source.
 */
@Inject
class LongStripDetector(
    private val getManga: GetManga,
    private val getEntryCustomInfo: GetEntryCustomInfo,
    private val readerPreferences: ReaderPreferences,
) {

    /** Reads the shapes of the pages in [dir], where [download] has just arrived, and remembers what they say. */
    fun measure(download: Download, dir: UniFile) {
        val shapes = ChapterDownloadUpscaler.pagesIn(dir).mapNotNull { page ->
            runCatching { page.openInputStream().source().buffer().use(ImageUtil::heightToWidth) }.getOrNull()
        }
        if (shapes.isEmpty()) return
        download.hasTallPages = areTall(shapes)
        remember(download.manga, download.hasTallPages)
    }

    /** The latest chapter decides, so that one odd chapter does not mark a series for good. */
    @Synchronized
    fun remember(manga: Manga, isLongStrip: Boolean) {
        val series = readerPreferences.longStripSeries
        when {
            isLongStrip == keyOf(manga) in series.get() -> return
            isLongStrip -> series += keyOf(manga)
            else -> series -= keyOf(manga)
        }
    }

    suspend fun isLongStrip(download: Download): Boolean {
        // Read again: the reading mode may have been set while the chapter waited in the queue.
        val manga = getManga.await(download.manga.id) ?: download.manga
        val edited = manga.withCustomInfo(getEntryCustomInfo.await(EntryId.Manga(manga.id)))
        return isLongStrip(
            mode = ReadingMode.fromPreference(manga.readingMode.toInt()),
            hasTallPages = download.hasTallPages,
            isTagged = defaultReaderType(edited.mangaType(download.source.name)) != null,
        )
    }

    companion object {
        /** A page this many times taller than wide is a piece of a strip; a page of a book is about 1.4 to 1.6. */
        private const val TALL_PAGE = 2f

        fun from(context: Context): LongStripDetector? = ImageEnhancer.from(context)?.stripDetector

        /**
         * Whether tall pages make up most of a chapter, from the height to width of each. They count by their length
         * on screen, so a short info card before the strips does not matter.
         */
        fun areTall(shapes: List<Float>): Boolean {
            val (tall, short) = shapes.partition { it > TALL_PAGE }
            return tall.sum() > short.sum()
        }

        /**
         * A long strip [mode] chosen for the series settles it, then tall pages. Short ones prove nothing, since some
         * sites cut strips up: then a paged [mode] settles it, and last the series' tags.
         */
        fun isLongStrip(mode: ReadingMode, hasTallPages: Boolean, isTagged: Boolean): Boolean =
            mode.type == ReadingMode.ViewerType.Webtoon || hasTallPages || (mode == ReadingMode.DEFAULT && isTagged)

        /** The mode auto webtoon takes for a series, any of whose merged [entries] was remembered; null otherwise. */
        fun rememberedMode(entries: List<Manga>, preferences: ReaderPreferences): Int? {
            val series = preferences.longStripSeries.get()
            return ReadingMode.WEBTOON.flagValue.takeIf { entries.any { keyOf(it) in series } }
        }

        // By source and url, which a restored backup keeps, where a row's id would name another series.
        private fun keyOf(manga: Manga) = "${manga.source}:${manga.url}"
    }
}
