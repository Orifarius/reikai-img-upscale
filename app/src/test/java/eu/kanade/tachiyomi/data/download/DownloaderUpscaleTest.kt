package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import nl.adaptivity.xmlutil.serialization.XML
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.manga.MangaPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.reader.upscale.ChapterDownloadUpscaler
import reikai.reader.upscale.LongStripDetector
import reikai.util.mockIoDispatcher
import reikai.util.sourceContacts
import reikai.util.stubUniFileStatics
import reikai.util.testAppScope
import reikai.util.unstubUniFileStatics
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.io.IOException

/** Upscaling on download beside the downloads themselves; the upscaler, the sources and the clock are faked. */
class DownloaderUpscaleTest {

    @TempDir
    lateinit var root: File

    private val mangaPreferences = MangaPreferences(EmittingPreferenceStore())
    private val downloadPreferences = DownloadPreferences(EmittingPreferenceStore()).apply {
        saveChaptersAsCBZ.set(false)
    }

    /** Chapter ids, as their page list was asked for and as their upscale began. */
    private val fetched = mutableListOf<String>()
    private val upscaled = mutableListOf<Long>()

    private var beforePages: suspend (String) -> Unit = {}
    private val upscaleEnds = (10L..12L).associateWith { CompletableDeferred<Unit>() }

    @BeforeEach
    fun setUp() {
        stubUniFileStatics()
        mockkObject(DiskUtil)
        every { DiskUtil.createNoMediaFile(any(), any()) } just runs
        mockkObject(ChapterDownloadUpscaler)
        every { ChapterDownloadUpscaler.isOn(any()) } returns true
        coEvery { ChapterDownloadUpscaler.upscaleDownloadedChapter(any(), any(), any(), any()) } coAnswers {
            val id = secondArg<Download>().chapter.id
            upscaled += id
            upscaleEnds.getValue(id).await()
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(ChapterDownloadUpscaler, LongStripDetector.Companion, DiskUtil)
        unstubUniFileStatics()
        Dispatchers.resetMain()
        unmockkStatic(Dispatchers::class)
    }

    @Test
    fun `a source downloads its next chapter while one is upscaled, a delay between them included`() = runTest {
        mangaPreferences.downloadChapterDelayMs().set(3_000L)
        val downloader = downloader(10L to 1L, 11L to 1L)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        upscaled shouldBe listOf(10L)
        fetched shouldBe listOf("u10", "u11")
        downloader.pause()
    }

    @Test
    fun `chapters are upscaled one at a time in queue order, whichever downloaded first`() = runTest {
        beforePages = { if (it == "u11") delay(5_000L) }
        val downloader = downloader(10L to 1L, 11L to 2L, 12L to 3L)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()
        upscaled shouldBe listOf(10L)

        upscaleEnds.getValue(10L).complete(Unit)
        testScheduler.advanceUntilIdle()
        upscaled shouldBe listOf(10L, 11L)

        upscaleEnds.values.forEach { it.complete(Unit) }
        testScheduler.advanceUntilIdle()
        upscaled shouldBe listOf(10L, 11L, 12L)
        savedChapters() shouldBe 3
        downloader.queueState.value shouldBe emptyList()
        downloader.isRunning shouldBe false
    }

    @Test
    fun `a source with only upscales left gives its place to the next one, and keeps its upscale`() = runTest {
        downloadPreferences.parallelSourceLimit.set(1)
        beforePages = { if (it == "u11") awaitCancellation() }
        val downloader = downloader(10L to 1L, 11L to 2L)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()
        fetched shouldBe listOf("u10", "u11")

        upscaleEnds.getValue(10L).complete(Unit)
        testScheduler.advanceUntilIdle()
        savedChapters() shouldBe 1
        downloader.pause()
    }

    @Test
    fun `chapters paused in their upscale and before it are both upscaled after a resume`() = runTest {
        val downloader = downloader(10L to 1L, 11L to 1L)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        downloader.pause()
        testScheduler.advanceUntilIdle()
        val _ = downloader.start()
        upscaleEnds.values.forEach { it.complete(Unit) }
        testScheduler.advanceUntilIdle()

        upscaled shouldBe listOf(10L, 10L, 11L)
        savedChapters() shouldBe 2
    }

    @Test
    fun `an upscale that fails fails its own chapter and the next one gets its turn`() = runTest {
        upscaleEnds.getValue(10L).completeExceptionally(IOException("no such folder"))
        upscaleEnds.getValue(11L).complete(Unit)
        val downloader = downloader(10L to 1L, 11L to 1L)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        savedChapters() shouldBe 1
        downloader.queueState.value.map { it.chapter.id to it.status } shouldBe listOf(10L to Download.State.ERROR)
    }

    @Test
    fun `a chapter's pages are measured though nothing upscales it`() = runTest {
        val measured = mutableListOf<Pair<Long, List<String?>>>()
        every { ChapterDownloadUpscaler.isOn(any()) } returns false
        mockkObject(LongStripDetector.Companion)
        every { LongStripDetector.from(any()) } returns mockk {
            every { measure(any(), any()) } answers {
                val pages = secondArg<UniFile>().listFiles().orEmpty().map { it.name }
                measured += firstArg<Download>().chapter.id to pages
            }
        }
        val downloader = downloader(10L to 1L)
        val _ = downloader.start()
        testScheduler.advanceUntilIdle()

        measured shouldBe listOf(10L to listOf("001.jpg"))
        savedChapters() shouldBe 1
    }

    private fun chapterFolders() = root.walk().filter { it.isDirectory && it.name.startsWith("Ch ") }

    private fun savedChapters() = chapterFolders().count { !it.name.endsWith(Downloader.TMP_DIR_SUFFIX) }

    /** Every chapter has one page, which is on disk already by the time the page list arrives. */
    private fun source(id: Long) = mockk<HttpSource> {
        every { this@mockk.id } returns id
        every { name } returns "S$id"
        every { this@mockk.toString() } returns "S$id"
        every { getChapterUrl(any()) } returns ""
        coEvery { getPageList(any()) } coAnswers {
            val url = firstArg<SChapter>().url
            fetched += url
            beforePages(url)
            chapterFolders().forEach { File(it, "001.jpg").writeText("page") }
            listOf(Page(0, imageUrl = url))
        }
    }

    /** A downloader with [chapters] queued: chapter ids to the source each comes from. */
    private suspend fun TestScope.downloader(vararg chapters: Pair<Long, Long>): Downloader {
        // The downloader restores its saved queue on Main as it is built and downloads on IO, both the test's clock.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        mockIoDispatcher(StandardTestDispatcher(testScheduler))
        val sources = chapters.map { it.second }.distinct().associateWith(::source)
        val context = mockk<Context>(relaxed = true)
        val downloader = Downloader(
            scope = testAppScope(),
            context = context,
            provider = DownloadProvider(
                context,
                mockk<StorageManager> { every { getDownloadsDirectory() } returns UniFile.fromFile(root) },
                LibraryPreferences(InMemoryPreferenceStore()),
            ),
            cache = mockk(relaxed = true),
            sourceManager = mockk<SourceManager>().also { manager ->
                sources.forEach { (id, source) -> coEvery { manager.get(id) } returns source }
            },
            chapterCache = mockk(relaxed = true),
            downloadPreferences = downloadPreferences,
            xml = XML.v1 {},
            getCategories = mockk { coEvery { await(any()) } returns emptyList() },
            getTracks = mockk { coEvery { await(any()) } returns emptyList() },
            store = mockk<DownloadStore>(relaxed = true) { coEvery { restore() } returns emptyList() },
            notifier = mockk(relaxed = true),
            mangaPreferences = mangaPreferences,
            sourceContacts = testScheduler.sourceContacts(),
        )
        chapters.forEach { (id, source) ->
            val manga = Manga.create().copy(id = source, source = source, title = "M$source")
            val chapter = Chapter.create().copy(id = id, mangaId = source, url = "u$id", name = "Ch $id")
            val _ = downloader.queueChapters(manga, listOf(chapter), autoStart = false)
        }
        return downloader
    }
}
