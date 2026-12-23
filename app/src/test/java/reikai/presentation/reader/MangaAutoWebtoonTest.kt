package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.reader.upscale.LongStripDetector
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.manga.model.Manga

/** RU: how the manga reader opens a series no tag calls a webtoon, by what its downloaded chapters looked like. */
class MangaAutoWebtoonTest {

    private val preferences = ReaderPreferences(InMemoryPreferenceStore())
    private val detector = LongStripDetector(mockk(), mockk(), preferences)

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @Test
    fun `a series whose last downloaded chapter was long strip opens as one`() = runTest {
        modeAfter { detector.remember(it, isLongStrip = true) } shouldBe ReadingMode.WEBTOON
    }

    @Test
    fun `a later chapter of short pages takes that back`() = runTest {
        modeAfter {
            detector.remember(it, isLongStrip = true)
            detector.remember(it, isLongStrip = false)
        } shouldBe ReadingMode.RIGHT_TO_LEFT
    }

    @Test
    fun `another series' chapters say nothing about this one`() = runTest {
        modeAfter { detector.remember(it.copy(url = "/other"), isLongStrip = true) } shouldBe ReadingMode.RIGHT_TO_LEFT
    }

    @ParameterizedTest
    @EnumSource(ReadingMode::class, names = ["LEFT_TO_RIGHT", "VERTICAL"])
    fun `a mode chosen by hand wins over the pages`(chosen: ReadingMode) = runTest {
        modeAfter(chosen) { detector.remember(it, isLongStrip = true) } shouldBe chosen
    }

    @Test
    fun `with auto webtoon off the pages change nothing`() = runTest {
        modeAfter(isAutoOn = false) { detector.remember(it, isLongStrip = true) } shouldBe ReadingMode.RIGHT_TO_LEFT
    }

    /** The mode an untagged series opens in, its reading mode set to [chosen], after its [downloads] were measured. */
    private suspend fun modeAfter(
        chosen: ReadingMode = ReadingMode.DEFAULT,
        isAutoOn: Boolean = true,
        downloads: (Manga) -> Unit,
    ): ReadingMode = MangaReaderViewModelHarness.create().use { harness ->
        val manga = harness.manga(1L, source = 1L, title = "Series")
        harness.chapter(10L, manga, number = 1.0)
        harness.setViewerFlags(manga.id, chosen.flagValue.toLong())
        downloads(manga)
        harness.open(
            harness.storedManga(manga.id),
            chapterId = 10L,
            preferences = mapOf(
                "reikai_long_strip_series" to preferences.longStripSeries.get(),
                "eh_use_auto_webtoon" to isAutoOn,
            ),
        ) { model, _ -> ReadingMode.fromPreference(model.getMangaReadingMode()) }
    }
}
