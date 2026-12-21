package reikai.reader.upscale

import ca.mpreg.imagedecoder.ImageDecoder
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import logcat.LogPriority
import reikai.presentation.reader.ReshapedPixels
import reikai.presentation.reader.WidePageShape
import reikai.presentation.reader.reshapePixels
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.ByteBuffer
import java.util.Collections
import java.util.IdentityHashMap

/** One reader page's upscale. The reader keeps one per page; [handle] and [strip] are under its page lock. */
class UpscalePageState {
    /** The model the page shows an upscale of, or null while it shows its original. */
    @Volatile
    var upscaledForModel: String? = null

    /** The model the page's image would not upscale with: unsupported, over a limit, or failed. */
    @Volatile
    var skippedForModel: String? = null

    @Volatile
    var isStaticSdr = false

    /** How the decode split or turned the image, which its upscale has to be as well. */
    @Volatile
    var wideShape: WidePageShape = WidePageShape.Whole

    var handle: ImageEnhancer.RequestHandle? = null

    /** The reader's image for a tall strip still filling in band by band; only the reader knows its type. */
    var strip: Any? = null

    /** Lets go of the page's request as it leaves the reader, or before it asks again. Under the reader's lock. */
    fun drop() {
        handle?.cancel()
        handle = null
        strip = null
    }
}

/**
 * Live upscaling for the high quality reader: which pages to upscale and when, and what to do with each result.
 * The reader keeps the pages and draws them, and lends what this needs through [Host], so its own file carries
 * hooks rather than this logic. [A] is any page of the reader, [P] one that shows an image.
 */
class WebGpuUpscale<A : Any, P : A>(
    private val host: Host<A, P>,
    private val enhancer: ImageEnhancer,
) {
    private val preferences = enhancer.preferences

    /** What the reader lends. [lock] is its page lock; the calls not marked as under it take it themselves. */
    interface Host<A : Any, P : A> {
        val lock: Any
        val destroyed: Boolean

        fun state(page: P): UpscalePageState

        fun readerPage(page: P): ReaderPage

        /** [anchor] as a page with an image, or null for one without (a chapter transition). */
        fun imagePage(anchor: A): P?

        /** Whether [page] is still the reader's page for its place. Under [lock]. */
        fun isCached(page: P): Boolean

        /** Every page with an image the reader holds. Under [lock]. */
        fun cachedPages(): List<P>

        /** The pages on screen whose image is decoded. */
        fun visiblePages(): List<P>

        fun isDecoded(page: P): Boolean

        /** The live entry of the page the reader is on. */
        fun current(): A?

        /** Up to [count] pages with an image after [anchor], in reading order; transitions are passed over. */
        fun ahead(anchor: A, count: Int): List<P>

        fun name(page: P): String

        /** Remakes every page from its source: an upscaled one shows its original again. */
        fun reloadAll()

        /**
         * Shows RGBA [pixels], [width] x [height], as [page]'s image: the finished upscale, or with [strip] the
         * stretched strip a tall page's bands fill in, kept as [UpscalePageState.strip]. False if it cannot now.
         */
        fun show(page: P, pixels: ByteBuffer, width: Int, height: Int, strip: Boolean): Boolean

        /** Uploads rows [y0] until [y1] of [pixels], [width] wide, into [page]'s strip. */
        fun showBand(page: P, pixels: ByteBuffer, width: Int, y0: Int, y1: Int)

        /** Finishes [page]'s strip from the whole upscale in [pixels]; false if the strip is gone. */
        fun finishStrip(page: P, pixels: ByteBuffer): Boolean

        /** Runs [block] on the reader's main thread. */
        fun post(block: () -> Unit)
    }

    /** Re-plans when the settings change; the reader calls this once, as it starts. */
    fun watchSettings(scope: CoroutineScope) {
        combine(
            preferences.enabled.changes(),
            preferences.liveModelId.changes(),
            preferences.preloadCount.changes(),
            preferences.maxInputWidth.changes(),
        ) { enabled, modelId, preload, maxWidth -> listOf(enabled, modelId, preload, maxWidth) }
            .distinctUntilChanged()
            .drop(1)
            .onEach { onSettingsChanged() }
            .launchIn(scope)
    }

    private fun onSettingsChanged() {
        val enabled = preferences.enabled.get()
        enhancer.cancelReaderJobs(unloadIfIdle = !enabled)
        val modelId = activeModelId()
        val reload = synchronized(host.lock) {
            host.cachedPages().map(host::state).onEach {
                // A new limit or model may take what the old one skipped.
                it.skippedForModel = null
            }.any {
                val shown = it.upscaledForModel
                // A strip still upscaling shows its top upscaled over a stretched rest, with no job left to finish
                // it once off. A model change restarts it from the stretched original instead.
                (shown != null && (!enabled || shown != modelId)) || (!enabled && it.strip != null)
            }
        }
        if (reload) {
            host.reloadAll()
        } else if (enabled) {
            synchronized(host.lock) { host.cachedPages().forEach { host.state(it).drop() } }
            host.current()?.let(::scheduleWindow)
        }
    }

    /** Stops the reader's jobs as it closes; a download being upscaled carries on. */
    fun release() = enhancer.cancelReaderJobs(unloadIfIdle = true)

    /** The cached upscale [page] can open as, and the model it is of, when live upscaling would show one. */
    fun cached(page: P): Pair<File, String>? {
        if (!wantsLive(page)) return null
        val modelId = activeModelId() ?: return null
        return enhancer.getCachedFile(sourceKey(host.readerPage(page)))?.let { it to modelId }
    }

    /**
     * [page] decoded: what upscaling needs to know of it, and another look at the window, from the main thread.
     * Under the reader's lock.
     */
    fun onDecoded(page: P, staticSdr: Boolean, shape: WidePageShape) {
        val state = host.state(page)
        state.isStaticSdr = staticSdr
        state.wideShape = shape
        if (staticSdr && !host.readerPage(page).isPreUpscaled && preferences.enabled.get() &&
            state.upscaledForModel == null
        ) {
            // Through the window, which keeps to the preload count: not every page decoded ahead is one to upscale.
            host.post { host.current()?.let(::scheduleWindow) }
        }
    }

    /** Asks for the pages on screen first, then the preload count's worth after [anchor]. */
    fun scheduleWindow(anchor: A) {
        if (host.destroyed || !preferences.enabled.get() || !enhancer.isEnabledAndReady()) return
        val modelId = activeModelId() ?: return
        fun due(page: P) = host.state(page).let { it.isStaticSdr && it.upscaledForModel != modelId }

        val asked = Collections.newSetFromMap(IdentityHashMap<P, Boolean>())
        for (page in host.visiblePages()) {
            if (due(page)) {
                schedule(page, ImageEnhancer.Priority.VISIBLE)
                asked += page
            }
        }
        host.imagePage(anchor)?.takeIf { it !in asked && host.isDecoded(it) && due(it) }?.let {
            schedule(it, ImageEnhancer.Priority.VISIBLE)
            asked += it
        }

        // The next pages by position, upscaled or not: each step makes the page it reaches, and past the chapter's
        // end loads the next one, so the walk keeps to the count.
        val ahead = preferences.preloadCount.get().coerceIn(0, 5)
        if (ahead <= 0) return
        for (page in host.ahead(anchor, ahead)) {
            val state = host.state(page)
            if (page in asked || state.upscaledForModel == modelId) continue
            if (host.readerPage(page).status == Page.State.Ready || (host.isDecoded(page) && state.isStaticSdr)) {
                schedule(page, ImageEnhancer.Priority.PRELOAD_NEXT)
                asked += page
            }
        }
    }

    private fun schedule(page: P, priority: ImageEnhancer.Priority) {
        val readerPage = host.readerPage(page)
        if (host.destroyed || !preferences.enabled.get() || readerPage.isPreUpscaled || !enhancer.isEnabledAndReady()) {
            return
        }
        val modelId = activeModelId() ?: return
        val state = host.state(page)
        if (state.upscaledForModel == modelId || state.skippedForModel == modelId) return
        if (readerPage.status != Page.State.Ready) return
        // Asked already, as urgently: the window asks again on every page turn.
        val asked = synchronized(host.lock) { state.handle }
        if (asked != null && asked.isActive && asked.priority.rank <= priority.rank) return

        val handle = enhancer.enqueue(
            sourceKey = sourceKey(readerPage),
            label = host.name(page),
            priority = priority,
            streamProvider = { readerPage.stream?.invoke() },
            listener = PageListener(page, state, modelId),
        )
        synchronized(host.lock) {
            val previous = state.handle
            if (!host.isCached(page)) {
                handle.cancel()
            } else {
                state.handle = handle
            }
            // Let go only now: the job this request joined keeps running for it.
            previous?.takeIf { it !== handle }?.cancel()
        }
    }

    /** Takes one page's upscale from the worker thread to the reader. */
    private inner class PageListener(
        private val page: P,
        private val state: UpscalePageState,
        private val modelId: String,
    ) : ImageEnhancer.Listener {
        private val label = host.name(page)

        override fun isStillWanted(): Boolean =
            !host.destroyed && preferences.enabled.get() && synchronized(host.lock) { host.isCached(page) }

        override fun onCachedFileReady(file: File) {
            if (!isStillWanted()) return
            runCatching {
                file.inputStream().use { input ->
                    ImageDecoder.open(input).use { dec ->
                        dec.decodeNext().use { frame ->
                            val pixels = shaped(frame.image, frame.width, frame.height)
                            if (host.show(page, pixels.pixels, pixels.width, pixels.height, strip = false)) shown()
                        }
                    }
                }
            }.onFailure { e ->
                logcat(LogPriority.WARN, e) { "Failed to install cached upscaled image for $label" }
            }
        }

        override fun onProgressiveBandReady(
            rgbaBuffer: ByteBuffer,
            outWidth: Int,
            outHeight: Int,
            bandOutY0: Int,
            bandOutY1: Int,
            firstBand: Boolean,
        ) {
            // A split or turned page waits for the whole image: a band is a strip of the unsplit one.
            if (!isStillWanted() || state.wideShape != WidePageShape.Whole) return
            runCatching {
                if (firstBand) {
                    host.show(page, rgbaBuffer, outWidth, outHeight, strip = true)
                } else {
                    host.showBand(page, rgbaBuffer, outWidth, bandOutY0, bandOutY1)
                }
            }.onFailure { e ->
                logcat(LogPriority.WARN, e) { "Progressive band upload failed for $label" }
            }
        }

        override fun onComplete(rgbaBuffer: ByteBuffer, outWidth: Int, outHeight: Int, wasProgressive: Boolean) {
            if (!isStillWanted()) return
            runCatching {
                if (wasProgressive && host.finishStrip(page, rgbaBuffer)) {
                    shown()
                    return
                }
                val pixels = shaped(rgbaBuffer, outWidth, outHeight)
                if (host.show(page, pixels.pixels, pixels.width, pixels.height, strip = false)) shown()
            }.onFailure { e ->
                logcat(LogPriority.WARN, e) { "Failed to install upscaled image for $label" }
            }
        }

        // Not asked again on every page turn, each time decoding the source only to skip it.
        override fun onSkippedOrFailed(reason: String) {
            state.skippedForModel = modelId
        }

        private fun shown() = synchronized(host.lock) {
            state.upscaledForModel = modelId
            state.strip = null
        }

        /** RGBA [pixels] split or turned as the page's decode did its original, which the upscale has to match. */
        private fun shaped(pixels: ByteBuffer, width: Int, height: Int): ReshapedPixels =
            reshapePixels(pixels, width, height, bytesPerPixel = 4, shape = state.wideShape)
    }

    private fun wantsLive(page: P): Boolean =
        !host.readerPage(page).isPreUpscaled && preferences.enabled.get() && enhancer.isEnabledAndReady()

    private fun activeModelId(): String? = enhancer.resolveSelectedModel()?.first?.id

    private fun sourceKey(page: ReaderPage): String =
        page.imageUrl?.takeIf { it.isNotEmpty() } ?: "${page.chapter.chapter.id}:${page.index}:${page.url}"
}
