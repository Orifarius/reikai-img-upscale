package reikai.reader.upscale

import android.content.Context
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryCustomInfo
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.File

/** The automatic download model: what counts as a long strip, and which installed model each kind gets. */
class AutoDownloadModelTest {

    // Page shapes are heights to widths, `|`-separated.
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a short info card before the strips does not matter, 1.4|17.8|17.8, true",
        "nor do many short pages around a long strip, 0.6|1.4|1.4|1.5|17.8, true",
        "manga pages are short, 1.4|1.5|0.7|1.4, false",
        "one tall page does not make a manga a strip, 1.4|1.4|1.4|1.4|3.0, false",
    )
    fun `a chapter's pages are tall when tall ones make up most of its length`(
        name: String,
        shapes: String,
        expected: Boolean,
    ) {
        LongStripDetector.areTall(shapes.split('|').map { it.toFloat() }) shouldBe expected
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a chosen long strip mode settles it, WEBTOON, false, false, true",
        "so does the one with gaps, CONTINUOUS_VERTICAL, false, false, true",
        "tall pages are strips even in a paged mode, LEFT_TO_RIGHT, true, false, true",
        "a strip cut into short pages is known by its tags, DEFAULT, false, true, true",
        "a chosen paged mode beats the tags, RIGHT_TO_LEFT, false, true, false",
        "nothing says long strip, DEFAULT, false, false, false",
    )
    fun `a long strip is told by the chosen mode, the pages, then the tags`(
        name: String,
        mode: ReadingMode,
        hasTallPages: Boolean,
        isTagged: Boolean,
        expected: Boolean,
    ) {
        LongStripDetector.isLongStrip(mode, hasTallPages, isTagged) shouldBe expected
    }

    @Test
    fun `a mode set while the chapter was queued counts`() = runTest {
        val queued = Manga.create().copy(id = 1L)
        val now = queued.copy(viewerFlags = ReadingMode.WEBTOON.flagValue.toLong())

        detector(now).isLongStrip(download(queued)) shouldBe true
    }

    @Test
    fun `tags edited by hand count`() = runTest {
        val manga = Manga.create().copy(id = 1L, genre = listOf("Manga"))
        val edited = mockk<EntryCustomInfo>(relaxed = true) { every { genre } returns listOf("Webtoon") }

        detector(manga, edited).isLongStrip(download(manga)) shouldBe true
    }

    @ParameterizedTest(name = "long strip {0}, installed {1}: {2}")
    @CsvSource(
        "true, strip|paged|live, strip",
        "false, strip|paged|live, paged",
        "true, paged|live, paged",
        "false, strip|live, strip",
        "true, live, live",
    )
    fun `the automatic choice takes the kind's model, or the other one where it is missing`(
        isLongStrip: Boolean,
        installed: String,
        expected: String,
        @TempDir dir: File,
    ) = runTest {
        val models = File(dir, "upscale_models").apply { mkdirs() }
        installed.split('|').forEach { File(models, fileOf(it)).writeText("x") }
        val context = mockk<Context> {
            every { noBackupFilesDir } returns dir
            every { assets } returns mockk { every { list(any()) } returns emptyArray() }
        }
        val preferences = UpscalePreferences(InMemoryPreferenceStore())
        preferences.downloadModelId.set(BuiltInUpscaleModels.AUTO_ID)
        val enhancer = ImageEnhancer(context, UpscaleModelStore(context), mockk(), preferences, mockk())

        enhancer.resolveDownloadModel { isLongStrip }?.first?.fileName shouldBe fileOf(expected)
    }

    private fun detector(stored: Manga, customInfo: EntryCustomInfo? = null) = LongStripDetector(
        getManga = mockk { coEvery { await(stored.id) } returns stored },
        getEntryCustomInfo = mockk { coEvery { await(any()) } returns customInfo },
        readerPreferences = mockk(),
    )

    private fun download(manga: Manga) =
        Download(mockk { every { name } returns "Source" }, manga, Chapter.create())

    private fun fileOf(role: String): String {
        val id = when (role) {
            "strip" -> BuiltInUpscaleModels.LONG_STRIP_ID
            "paged" -> BuiltInUpscaleModels.DEFAULT_DOWNLOAD_ID
            else -> BuiltInUpscaleModels.DEFAULT_LIVE_ID
        }
        return BuiltInUpscaleModels.findById(id)!!.fileName
    }
}
