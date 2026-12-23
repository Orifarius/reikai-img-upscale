package eu.kanade.tachiyomi.data.download.model

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Duration.Companion.milliseconds

data class Download(
    val source: HttpSource,
    val manga: Manga,
    val chapter: Chapter,
) {
    @Transient
    private val _pagesFlow = MutableStateFlow<List<Page>?>(null)

    @Transient
    val pagesFlow = _pagesFlow.asStateFlow()
    var pages: List<Page>?
        get() = _pagesFlow.value
        set(pages) {
            _pagesFlow.value = pages
        }

    // RK: why the last attempt failed, shown by the download queue while the status is ERROR
    @Transient
    var failure: String? = null

    val downloadedImages: Int
        get() = pages?.count { it.status == Page.State.Ready } ?: 0

    @Transient
    private val _statusFlow = MutableStateFlow(State.NOT_DOWNLOADED)

    @Transient
    val statusFlow = _statusFlow.asStateFlow()
    var status: State
        get() = _statusFlow.value
        set(status) {
            _statusFlow.value = status
        }

    // RU --> Post-download NPU upscaling progress (0..100), or null while downloading normally
    @Transient
    private val _upscaleProgressFlow = MutableStateFlow<Int?>(null)

    var upscaleProgress: Int?
        get() = _upscaleProgressFlow.value
        set(value) {
            _upscaleProgressFlow.value = value?.coerceIn(0, 100)
        }

    // Its pages are in and it waits to be upscaled, or is: its source no longer counts it.
    @Transient
    private val _isUpscalingFlow = MutableStateFlow(false)

    @Transient
    val isUpscalingFlow = _isUpscalingFlow.asStateFlow()
    var isUpscaling: Boolean
        get() = _isUpscalingFlow.value
        set(value) {
            _isUpscalingFlow.value = value
        }

    // Whether its pages are pieces of a long strip, once they are in.
    @Transient
    var hasTallPages: Boolean = false

    // While a chapter is upscaled, its progress is the upscale's.
    @Transient
    val progressFlow = combine(
        _pagesFlow.flatMapLatest { pages ->
            if (pages == null) {
                flowOf(0)
            } else {
                combine(pages.map(Page::progressFlow)) { it.average().toInt() }
            }
        },
        _upscaleProgressFlow,
    ) { downloadPct, upscalePct -> upscalePct ?: downloadPct }
        .distinctUntilChanged()
        .debounce(50.milliseconds)
    // RU <--

    val progress: Int
        get() {
            upscaleProgress?.let { return it } // RU
            val pages = pages ?: return 0
            return pages.map(Page::progress).average().toInt()
        }

    enum class State(val value: Int) {
        NOT_DOWNLOADED(0),
        QUEUE(1),
        DOWNLOADING(2),
        DOWNLOADED(3),
        ERROR(4),
    }
}
