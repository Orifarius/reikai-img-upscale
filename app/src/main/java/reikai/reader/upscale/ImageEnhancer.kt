package reikai.reader.upscale

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import ca.mpreg.imagedecoder.ImageDecoder
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates on-device AI image upscaling on a single dedicated NPU worker thread.
 *
 * Key properties:
 * - Visible pages run at highest priority, preempting queued background preloads and download batches.
 * - Live WebGPU mode streams tile rows from [Bitmap] (< 1 MB Java heap) into a direct RGBA
 *   [ByteBuffer] with progressive bands for tall webtoons.
 * - Post-download batch mode writes directly into an output [Bitmap] and streams encoded WebP/JPEG
 *   straight to disk (zero intermediate ByteBuffer or ByteArrayOutputStream), keeping Java heap < 5 MB.
 * - Idle timeout automatically unloads the compiled TPU model when no work arrives for 15 s.
 */
@Inject
@SingleIn(AppScope::class)
class ImageEnhancer(
    private val context: Context,
    val modelStore: UpscaleModelStore,
    val cache: ImageEnhancementCache,
    val preferences: UpscalePreferences,
    val stripDetector: LongStripDetector,
) {
    enum class Priority(val rank: Int) {
        VISIBLE(0),
        PRELOAD_NEXT(1),
        PRELOAD_PREV(2),
        DOWNLOAD_BATCH(3),
    }

    data class BatchOutputResult(
        val extension: String,
        val srcWidth: Int,
        val srcHeight: Int,
        val outWidth: Int,
        val outHeight: Int,
    )

    sealed interface Status {
        data object Idle : Status
        data class Running(val label: String, val doneTiles: Int, val totalTiles: Int) : Status
        data class BatchRunning(
            val chapterId: Long,
            val chapterName: String,
            val pageIndex: Int,
            val totalPages: Int,
            val doneTiles: Int,
            val totalTiles: Int,
            val modelTag: String,
        ) : Status
        data class Done(val summary: String) : Status
        data class Skipped(val reason: String) : Status
        data class Error(val message: String) : Status
    }

    /**
     * Callbacks delivered from the worker thread for a single live reader upscale request. Exactly one
     * of [onCachedFileReady], [onComplete], [onSkippedOrFailed] and [onCancelled] ends a request.
     */
    interface Listener {
        fun isStillWanted(): Boolean
        fun onCachedFileReady(file: File)
        fun onProgressiveBandReady(
            rgbaBuffer: ByteBuffer,
            outWidth: Int,
            outHeight: Int,
            bandOutY0: Int,
            bandOutY1: Int,
            firstBand: Boolean,
        )
        fun onComplete(rgbaBuffer: ByteBuffer, outWidth: Int, outHeight: Int, wasProgressive: Boolean)

        /** This image will not upscale with these settings: unsupported, over a limit, or it failed. */
        fun onSkippedOrFailed(reason: String) {}

        /** Dropped unfinished: cancelled, unwanted or preempted. Asking again may well succeed. */
        fun onCancelled() {}
    }

    /** One request's share of a job, which every request for the same image shares. */
    class RequestHandle internal constructor(
        private val job: QueuedJob,
        private val listener: Listener,
        /** What this request asked for; the job runs at the highest any of its requests asked. */
        val priority: Priority,
        private val onCancel: (QueuedJob, Listener) -> Unit,
    ) {
        private val cancelled = AtomicBoolean(false)

        /** Its result may still come: neither cancelled nor delivered. */
        val isActive: Boolean
            get() = !cancelled.get() && !job.cancelled.get() && job.isOpen

        /** Stops this request's callbacks; the job stops only once no request wants it. */
        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                onCancel(job, listener)
            }
        }
    }

    internal class BatchSpec(
        val chapterId: Long,
        val chapterName: String,
        val pageIndex: Int,
        val totalPages: Int,
        val model: Pair<UpscaleModelSpec, File>,
        val writeOutput: (extension: String, writer: (OutputStream) -> Boolean) -> Boolean,
        val onTileProgress: (doneTiles: Int, totalTiles: Int) -> Unit,
        val deferred: CompletableDeferred<BatchOutputResult?>,
    )

    internal class QueuedJob(
        val key: String,
        val label: String,
        priority: Priority,
        sequence: Long,
        val streamProvider: () -> InputStream?,
        listener: Listener,
        val batch: BatchSpec? = null,
    ) : Comparable<QueuedJob> {
        // Changed only while the job is out of the queue, which orders by them on insert.
        @Volatile
        var priority: Priority = priority

        @Volatile
        var sequence: Long = sequence

        val cancelled = AtomicBoolean(false)
        val preempted = AtomicBoolean(false)

        // Guards the subscribers. Taken under the enhancer's lock, never the other way round, and
        // never held while a listener runs.
        private val subscriberLock = Any()
        private val subscribers = ArrayList<Listener>(1).apply { add(listener) }

        /** False once a final callback went out: a later request needs a job of its own. */
        @Volatile
        var isOpen = true
            private set

        /** Bumped by every [subscribe], so the worker can tell that a request joined while it vetted. */
        @Volatile
        var joins = 0
            private set

        fun subscribe(listener: Listener): Boolean {
            synchronized(subscriberLock) {
                if (!isOpen) return false
                subscribers += listener
                joins++
                return true
            }
        }

        /** True when [listener] was the last subscriber. */
        fun unsubscribe(listener: Listener): Boolean = synchronized(subscriberLock) {
            subscribers.remove(listener)
            subscribers.isEmpty()
        }

        private fun current(): List<Listener> = synchronized(subscriberLock) { subscribers.toList() }

        /** Who a final callback goes to: everyone, once. */
        private fun close(): List<Listener> {
            synchronized(subscriberLock) {
                if (!isOpen) return emptyList()
                isOpen = false
                return subscribers.toList()
            }
        }

        /** Every callback, fanned out to the subscribers; a buffer goes as a view of its own to each. */
        val listener: Listener = object : Listener {
            override fun isStillWanted() = current().any { it.isStillWanted() }

            override fun onCachedFileReady(file: File) = close().forEach { it.onCachedFileReady(file) }

            override fun onProgressiveBandReady(
                rgbaBuffer: ByteBuffer,
                outWidth: Int,
                outHeight: Int,
                bandOutY0: Int,
                bandOutY1: Int,
                firstBand: Boolean,
            ) = current().forEach {
                it.onProgressiveBandReady(rgbaBuffer.view(), outWidth, outHeight, bandOutY0, bandOutY1, firstBand)
            }

            override fun onComplete(rgbaBuffer: ByteBuffer, outWidth: Int, outHeight: Int, wasProgressive: Boolean) =
                close().forEach { it.onComplete(rgbaBuffer.view(), outWidth, outHeight, wasProgressive) }

            override fun onSkippedOrFailed(reason: String) = close().forEach { it.onSkippedOrFailed(reason) }

            override fun onCancelled() = close().forEach { it.onCancelled() }
        }

        private fun ByteBuffer.view(): ByteBuffer = duplicate().apply { clear() }

        override fun compareTo(other: QueuedJob): Int {
            val p = priority.rank.compareTo(other.priority.rank)
            if (p != 0) return p
            // Within VISIBLE, newest request wins (LIFO); within PRELOAD/BATCH, oldest wins (FIFO).
            return if (priority == Priority.VISIBLE) {
                other.sequence.compareTo(sequence)
            } else {
                sequence.compareTo(other.sequence)
            }
        }
    }

    private val backend: UpscaleBackend = LiteRtTensorG5Backend()
    private val queue = PriorityBlockingQueue<QueuedJob>()
    private val seqGen = AtomicLong(0L)

    /**
     * Guards the queue's bookkeeping. Never call a [Listener] while holding it: the reader's listener
     * takes the page lock, and the reader cancels jobs, which takes this one, while holding that.
     */
    private val lock = Any()
    private val pendingByKey = HashMap<String, QueuedJob>()
    private val activeBatchChapters = LinkedHashSet<Long>()

    @Volatile
    private var activeJob: QueuedJob? = null

    @Volatile
    private var unloadRequested = false

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Reikai-TPU-Upscaler").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    init {
        worker.execute(::workerLoop)
    }

    fun probeBackend(): BackendProbe = backend.probeStatus(context)

    fun isEnabledAndReady(): Boolean {
        if (!preferences.enabled.get()) return false
        if (!probeBackend().available) return false
        return resolveSelectedModel() != null
    }

    /** True when the NPU backend and a compiled download model are ready (independent of live reader toggle). */
    fun isReadyForBatchUpscale(): Boolean {
        if (!probeBackend().available) return false
        return modelStore.listInstalledModels().isNotEmpty()
    }

    fun resolveSelectedModel(): Pair<UpscaleModelSpec, File>? {
        val prefId = preferences.liveModelId.get()
        return modelStore.resolveModel(prefId)
    }

    /** The model for a downloaded chapter. [isLongStrip] reads its pages, so only the automatic choice asks. */
    suspend fun resolveDownloadModel(isLongStrip: suspend () -> Boolean): Pair<UpscaleModelSpec, File>? {
        val prefId = preferences.downloadModelId.get()
        if (prefId != BuiltInUpscaleModels.AUTO_ID) return modelStore.resolveModel(prefId)
        val strip = BuiltInUpscaleModels.LONG_STRIP_ID
        val paged = BuiltInUpscaleModels.DEFAULT_DOWNLOAD_ID
        return if (isLongStrip()) modelStore.resolveModel(strip, paged) else modelStore.resolveModel(paged, strip)
    }

    fun getCachedFile(sourceKey: String): File? {
        if (!preferences.enabled.get()) return null
        val (spec, modelFile) = resolveSelectedModel() ?: return null
        val key = cache.cacheKey(sourceKey, spec.cacheId, modelFile.length())
        return cache.getFile(key)
    }

    /**
     * Upscales a downloaded chapter page directly into a caller-managed output stream (zero
     * intermediate ByteBuffer or ByteArrayOutputStream) at [Priority.DOWNLOAD_BATCH] priority.
     */
    suspend fun upscaleStreamToOutput(
        chapterId: Long,
        chapterName: String,
        pageIndex: Int,
        totalPages: Int,
        model: Pair<UpscaleModelSpec, File>,
        streamProvider: () -> InputStream?,
        writeOutput: (extension: String, writer: (OutputStream) -> Boolean) -> Boolean,
        onTileProgress: (doneTiles: Int, totalTiles: Int) -> Unit,
    ): BatchOutputResult? {
        if (!isReadyForBatchUpscale()) return null
        val deferred = CompletableDeferred<BatchOutputResult?>()
        val cancelledFlag = AtomicBoolean(false)
        val label = "$chapterName [${pageIndex + 1}/$totalPages]"
        val uniqueKey = "dl_${seqGen.incrementAndGet()}_$label"

        val batchSpec = BatchSpec(
            chapterId = chapterId,
            chapterName = chapterName,
            pageIndex = pageIndex,
            totalPages = totalPages,
            model = model,
            writeOutput = writeOutput,
            onTileProgress = onTileProgress,
            deferred = deferred,
        )

        val job = QueuedJob(
            key = uniqueKey,
            label = label,
            priority = Priority.DOWNLOAD_BATCH,
            sequence = seqGen.incrementAndGet(),
            streamProvider = streamProvider,
            listener = object : Listener {
                override fun isStillWanted(): Boolean = !cancelledFlag.get() && deferred.isActive
                override fun onCachedFileReady(file: File) { deferred.complete(null) }
                override fun onProgressiveBandReady(
                    rgbaBuffer: ByteBuffer,
                    outWidth: Int,
                    outHeight: Int,
                    bandOutY0: Int,
                    bandOutY1: Int,
                    firstBand: Boolean,
                ) = Unit
                override fun onComplete(
                    rgbaBuffer: ByteBuffer,
                    outWidth: Int,
                    outHeight: Int,
                    wasProgressive: Boolean,
                ) { deferred.complete(null) }
                override fun onSkippedOrFailed(reason: String) { deferred.complete(null) }
                override fun onCancelled() { deferred.complete(null) }
            },
            batch = batchSpec,
        )

        synchronized(lock) {
            pendingByKey[uniqueKey] = job
            queue.offer(job)
        }

        return try {
            deferred.await()
        } finally {
            cancelledFlag.set(true)
            job.cancelled.set(true)
            synchronized(lock) {
                if (pendingByKey[uniqueKey] === job) {
                    pendingByKey.remove(uniqueKey)
                }
                queue.remove(job)
            }
        }
    }

    /**
     * Asks for [sourceKey] upscaled. A request for an image already queued or running joins that job, so
     * every page showing the image (a split page's two halves, a page shown again) gets the result.
     */
    fun enqueue(
        sourceKey: String,
        label: String,
        priority: Priority,
        streamProvider: () -> InputStream?,
        listener: Listener,
    ): RequestHandle {
        synchronized(lock) {
            val job = join(sourceKey, listener)?.also { promote(it, priority) }
                ?: QueuedJob(
                    key = sourceKey,
                    label = label,
                    priority = priority,
                    sequence = seqGen.incrementAndGet(),
                    streamProvider = streamProvider,
                    listener = listener,
                ).also {
                    pendingByKey[sourceKey] = it
                    queue.offer(it)
                }

            if (priority == Priority.VISIBLE) {
                activeJob?.takeIf { it.priority != Priority.VISIBLE && it.key != sourceKey }?.let { runningJob ->
                    if (runningJob.priority == Priority.DOWNLOAD_BATCH) {
                        runningJob.preempted.set(true)
                    }
                    runningJob.cancelled.set(true)
                }
            }
            return RequestHandle(job, listener, priority, ::detach)
        }
    }

    /** Adds [listener] to the reader job for [key] still to deliver: the one running, else the one queued. Under [lock]. */
    private fun join(key: String, listener: Listener): QueuedJob? =
        listOfNotNull(activeJob, pendingByKey[key]).firstOrNull {
            it.key == key && it.batch == null && !it.cancelled.get() && it.subscribe(listener)
        }

    /** Raises [job] to [priority]; a visible request also makes it the newest. Under [lock]. */
    private fun promote(job: QueuedJob, priority: Priority) {
        val raise = priority.rank < job.priority.rank
        if (!raise && priority != Priority.VISIBLE) return
        // Out of the queue to re-rank it; not in it, the worker has it and only preemption reads its rank.
        val queued = queue.remove(job)
        if (raise) job.priority = priority
        if (queued) {
            job.sequence = seqGen.incrementAndGet()
            queue.offer(job)
        }
    }

    /** A request let go of [job]: the job stops once no request wants it. */
    private fun detach(job: QueuedJob, listener: Listener) {
        synchronized(lock) {
            if (!job.unsubscribe(listener)) return
            job.cancelled.set(true)
            if (pendingByKey[job.key] === job) {
                pendingByKey.remove(job.key)
            }
            queue.remove(job)
        }
    }

    /**
     * Cancels queued and in-flight reader jobs without interrupting background download upscaling.
     */
    fun cancelReaderJobs(unloadIfIdle: Boolean = false) {
        synchronized(lock) {
            val toCancel = queue.filter { it.priority != Priority.DOWNLOAD_BATCH }
            toCancel.forEach {
                it.cancelled.set(true)
                queue.remove(it)
                if (pendingByKey[it.key] === it) pendingByKey.remove(it.key)
            }
            activeJob?.takeIf { it.priority != Priority.DOWNLOAD_BATCH }?.cancelled?.set(true)
            if (unloadIfIdle) {
                unloadRequested = true
            }
        }
    }

    fun cancelAll(unloadModel: Boolean = false) {
        val dropped = synchronized(lock) {
            val queued = queue.toList()
            queued.forEach { it.cancelled.set(true) }
            queue.clear()
            pendingByKey.clear()
            activeJob?.let {
                // Not back in line as a preempted download page would be.
                it.preempted.set(false)
                it.cancelled.set(true)
            }
            if (unloadModel) {
                unloadRequested = true
            }
            queued
        }
        dropped.forEach { it.listener.onCancelled() }
    }

    fun beginBatchChapter(chapterId: Long, chapterName: String, totalPages: Int, modelTag: String) {
        synchronized(lock) {
            activeBatchChapters.add(chapterId)
            if (_status.value !is Status.BatchRunning) {
                _status.value = Status.BatchRunning(
                    chapterId = chapterId,
                    chapterName = chapterName,
                    pageIndex = 0,
                    totalPages = totalPages,
                    doneTiles = 0,
                    totalTiles = 0,
                    modelTag = modelTag,
                )
            }
        }
    }

    fun updateBatchPage(chapterId: Long, chapterName: String, pageIndex: Int, totalPages: Int, modelTag: String) {
        synchronized(lock) {
            val current = _status.value as? Status.BatchRunning
            if (current == null || current.chapterId == chapterId) {
                _status.value = Status.BatchRunning(
                    chapterId = chapterId,
                    chapterName = chapterName,
                    pageIndex = pageIndex,
                    totalPages = totalPages,
                    doneTiles = 0,
                    totalTiles = 0,
                    modelTag = modelTag,
                )
            }
        }
    }

    fun endBatchChapter(chapterId: Long, summary: String? = null) {
        synchronized(lock) {
            activeBatchChapters.remove(chapterId)
            if (activeBatchChapters.isEmpty()) {
                if (summary != null && queue.isEmpty() && activeJob == null) {
                    _status.value = Status.Done(summary)
                } else if ((_status.value as? Status.BatchRunning)?.chapterId == chapterId) {
                    _status.value = Status.Idle
                }
            }
        }
    }

    fun reportBatchFinished(summary: String) {
        if (queue.isEmpty() && activeJob == null) {
            _status.value = Status.Done(summary)
        }
    }

    private fun workerLoop() {
        while (true) {
            val job = try {
                queue.poll(IDLE_UNLOAD_SECONDS, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                return
            }

            if (job == null) {
                // Idle timeout: unload TPU model & scratch arrays to reclaim memory
                runCatching { backend.unloadModel() }
                unloadRequested = false
                val hasActiveBatch = synchronized(lock) { activeBatchChapters.isNotEmpty() }
                if (_status.value is Status.Running || (_status.value is Status.BatchRunning && !hasActiveBatch)) {
                    _status.value = Status.Idle
                }
                continue
            }

            val joins = job.joins
            val wanted = !job.cancelled.get() && job.listener.isStillWanted()
            val accepted = synchronized(lock) {
                if (!wanted && !job.cancelled.get() && job.joins != joins) {
                    // A request joined after the vote: back in line, to be asked again.
                    queue.offer(job)
                    return@synchronized null
                }
                if (pendingByKey[job.key] === job) {
                    pendingByKey.remove(job.key)
                }
                // Asked again: a cancel may have landed since.
                (wanted && !job.cancelled.get()).also { run ->
                    if (run) {
                        activeJob = job
                        unloadRequested = false
                    }
                }
            } ?: continue
            if (!accepted) {
                job.listener.onCancelled()
                continue
            }

            var finishedNormally = false
            try {
                finishedNormally = if (job.batch != null) {
                    processBatchJob(job, job.batch)
                } else {
                    processLiveJob(job)
                }
            } catch (e: OutOfMemoryError) {
                logcat(LogPriority.WARN) { "Upscale OOM on ${job.label}" }
                _status.value = Status.Error("Out of memory (skipped)")
                job.listener.onSkippedOrFailed("Out of memory")
                runCatching { backend.unloadModel() }
                finishedNormally = true
            } catch (t: Throwable) {
                logcat(LogPriority.ERROR, t) { "Upscale failed on ${job.label}" }
                _status.value = Status.Error(t.message ?: t.javaClass.simpleName)
                job.listener.onSkippedOrFailed(t.message ?: t.javaClass.simpleName)
                finishedNormally = true
            } finally {
                val stillWanted = !finishedNormally && job.batch != null && job.listener.isStillWanted()
                val retry = synchronized(lock) {
                    if (activeJob === job) {
                        activeJob = null
                    }
                    // A download page a visible one preempted goes back in line; a cancelAll since has
                    // cleared the flag. The same job, so its download can still take it back out.
                    (stillWanted && job.preempted.getAndSet(false)).also { back ->
                        if (back) {
                            job.cancelled.set(false)
                            pendingByKey[job.key] = job
                            queue.offer(job)
                        }
                    }
                }
                if (!finishedNormally && !retry) {
                    job.listener.onCancelled()
                }
                if (unloadRequested && queue.isEmpty()) {
                    runCatching { backend.unloadModel() }
                    unloadRequested = false
                }
                val hasActiveBatch = synchronized(lock) { activeBatchChapters.isNotEmpty() }
                if (queue.isEmpty() &&
                    (_status.value is Status.Running || (_status.value is Status.BatchRunning && !hasActiveBatch))
                ) {
                    _status.value = Status.Idle
                }
            }
        }
    }

    /** Zero-ByteBuffer, streaming-to-disk batch upscale path for downloaded chapters. */
    private fun processBatchJob(job: QueuedJob, batch: BatchSpec): Boolean {
        val isCancelled = { job.cancelled.get() || !job.listener.isStillWanted() }
        if (isCancelled()) return false

        val (spec, modelFile) = batch.model
        val modelTag = spec.shortTag

        val decodeOutcome = decodeSourceBitmap(job.streamProvider)
        val srcBitmap = decodeOutcome.bitmap ?: run {
            batch.deferred.complete(null)
            return true
        }

        var outBitmap: Bitmap? = null
        try {
            val srcW = srcBitmap.width
            val srcH = srcBitmap.height

            val maxWidth = preferences.maxInputWidth.get()
            if (maxWidth > 0 && srcW >= maxWidth) {
                batch.deferred.complete(null)
                return true
            }

            val outW = srcW * spec.scale
            val outH = srcH * spec.scale
            val outPixels = outW.toLong() * outH.toLong()
            if (outPixels <= 0L || outPixels > MAX_BATCH_OUTPUT_PIXELS) {
                batch.deferred.complete(null)
                return true
            }

            if (isCancelled()) return false

            backend.ensureLoaded(context, modelFile, spec)
            if (isCancelled()) return false

            outBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)

            val completed = backend.upscaleToBitmap(
                srcBitmap = srcBitmap,
                outBitmap = outBitmap,
                isCancelled = isCancelled,
                onTileProgress = { done, total ->
                    _status.value = Status.BatchRunning(
                        chapterId = batch.chapterId,
                        chapterName = batch.chapterName,
                        pageIndex = batch.pageIndex,
                        totalPages = batch.totalPages,
                        doneTiles = done,
                        totalTiles = total,
                        modelTag = modelTag,
                    )
                    batch.onTileProgress(done, total)
                },
            )

            // Recycle source immediately before disk compression
            srcBitmap.recycle()

            if (!completed || isCancelled()) return false

            val useJpeg = outW > WEBP_MAX_DIM || outH > WEBP_MAX_DIM
            val format = if (useJpeg) {
                Bitmap.CompressFormat.JPEG
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            val quality = if (useJpeg) 96 else 95
            val ext = if (useJpeg) "jpg" else "webp"

            val written = batch.writeOutput(ext) { out ->
                outBitmap.compress(format, quality, out)
            }
            if (written) {
                batch.deferred.complete(
                    BatchOutputResult(
                        extension = ext,
                        srcWidth = srcW,
                        srcHeight = srcH,
                        outWidth = outW,
                        outHeight = outH,
                    ),
                )
            } else {
                batch.deferred.complete(null)
            }
            return true
        } finally {
            if (!srcBitmap.isRecycled) srcBitmap.recycle()
            outBitmap?.recycle()
        }
    }

    /** Live reader upscale path (progressive WebGPU RGBA ByteBuffer). */
    private fun processLiveJob(job: QueuedJob): Boolean {
        if (!preferences.enabled.get()) return false
        val isCancelled = { job.cancelled.get() || !job.listener.isStillWanted() }
        if (isCancelled()) return false

        val resolved = resolveSelectedModel()
        if (resolved == null) {
            _status.value = Status.Skipped("No model installed")
            job.listener.onSkippedOrFailed("No model installed")
            return true
        }
        val (spec, modelFile) = resolved

        val cacheKey = cache.cacheKey(job.key, spec.cacheId, modelFile.length())
        cache.getFile(cacheKey)?.let { cachedFile ->
            if (!isCancelled()) {
                _status.value = Status.Done("Loaded from cache (${spec.displayName})")
                job.listener.onCachedFileReady(cachedFile)
                return true
            }
            return false
        }
        // A strip cached in slices: put back together, it goes out as a fresh upscale does, without the NPU.
        cache.getSliced(cacheKey)?.let { sliced ->
            if (isCancelled()) return false
            val rgba = cache.readSliced(sliced)
            if (rgba != null && !isCancelled()) {
                _status.value = Status.Done("Loaded from cache (${spec.displayName})")
                job.listener.onComplete(rgba, sliced.width, sliced.height, wasProgressive = false)
                return true
            }
            if (rgba != null) return false
            logcat(LogPriority.WARN) { "Unreadable cached slices for ${job.label}; upscaling again" }
        }

        val decodeOutcome = decodeSourceBitmap(job.streamProvider)
        val srcBitmap = decodeOutcome.bitmap ?: run {
            val reason = decodeOutcome.skipReason ?: "Decode failed"
            logcat(LogPriority.INFO) { "Upscale skipped for ${job.label}: $reason" }
            _status.value = Status.Skipped(reason)
            job.listener.onSkippedOrFailed(reason)
            return true
        }

        try {
            val srcW = srcBitmap.width
            val srcH = srcBitmap.height

            val maxWidth = preferences.maxInputWidth.get()
            if (maxWidth > 0 && srcW >= maxWidth) {
                val reason = "Skipped (${srcW}x${srcH}, width >= $maxWidth px)"
                logcat(LogPriority.INFO) { "Upscale $reason for ${job.label}" }
                _status.value = Status.Skipped(reason)
                job.listener.onSkippedOrFailed(reason)
                return true
            }

            val outW = srcW * spec.scale
            val outH = srcH * spec.scale
            val outPixels = outW.toLong() * outH.toLong()
            if (outPixels <= 0L || outPixels > MAX_LIVE_OUTPUT_PIXELS) {
                val reason = "Skipped (${outW}x${outH} > ${MAX_LIVE_OUTPUT_PIXELS / 1_000_000} MP live limit)"
                logcat(LogPriority.INFO) { "Upscale $reason for ${job.label}" }
                _status.value = Status.Skipped(reason)
                job.listener.onSkippedOrFailed(reason)
                return true
            }

            if (isCancelled()) return false

            backend.ensureLoaded(context, modelFile, spec)
            if (isCancelled()) return false

            val outRgba = ByteBuffer.allocateDirect((outPixels * 4L).toInt())
            val isTallStrip = srcH > TALL_STRIP_THRESHOLD
            val bandTileRows = if (isTallStrip) PROGRESSIVE_BAND_TILE_ROWS else 0

            if (isTallStrip) {
                prefillNearest2x(srcBitmap, spec.scale, outRgba)
            }

            var firstBand = true
            val startedNs = System.nanoTime()

            val completed = backend.upscaleRgba(
                srcBitmap = srcBitmap,
                outRgba = outRgba,
                bandTileRows = bandTileRows,
                isCancelled = isCancelled,
                onTileProgress = { done, total ->
                    _status.value = Status.Running(job.label, done, total)
                },
                onBandReady = if (isTallStrip) {
                    { bandOutY0, bandOutY1 ->
                        if (!isCancelled()) {
                            job.listener.onProgressiveBandReady(
                                rgbaBuffer = outRgba.duplicate().apply { clear() },
                                outWidth = outW,
                                outHeight = outH,
                                bandOutY0 = bandOutY0,
                                bandOutY1 = bandOutY1,
                                firstBand = firstBand,
                            )
                            firstBand = false
                        }
                    }
                } else {
                    null
                },
            )

            // Free source bitmap immediately after tiling completes
            srcBitmap.recycle()

            if (!completed || isCancelled()) return false

            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
            val elapsedSec = "%.1f".format(elapsedMs / 1000.0)
            val summary = "Upscaled ${srcW}x${srcH} -> ${outW}x${outH} in ${elapsedSec}s"
            logcat(LogPriority.INFO) { "$summary (${spec.id}) for ${job.label}" }
            _status.value = Status.Done(summary)

            job.listener.onComplete(
                rgbaBuffer = outRgba.duplicate().apply { clear() },
                outWidth = outW,
                outHeight = outH,
                wasProgressive = isTallStrip && !firstBand,
            )

            cache.putRgba(cacheKey, outRgba.duplicate().apply { clear() }, outW, outH)
            return true
        } finally {
            if (!srcBitmap.isRecycled) srcBitmap.recycle()
        }
    }

    private data class DecodeOutcome(val bitmap: Bitmap?, val skipReason: String? = null)

    private fun decodeSourceBitmap(streamProvider: () -> InputStream?): DecodeOutcome {
        val stream = streamProvider() ?: return DecodeOutcome(null, "Stream unavailable")
        var skipReason: String? = null
        val decoded = stream.use { input ->
            runCatching {
                ImageDecoder.open(input).use { dec ->
                    if (dec.isHdr || dec.hdrKind != ImageDecoder.HdrKind.NONE) {
                        skipReason = "Skipped (HDR image)"
                        return DecodeOutcome(null, skipReason)
                    }
                    if (dec.isAnimated) {
                        skipReason = "Skipped (animated image)"
                        return DecodeOutcome(null, skipReason)
                    }
                    dec.decodeToBitmap()
                }
            }.onFailure { e ->
                logcat(LogPriority.DEBUG, e) { "ImageDecoder decodeToBitmap failed, trying BitmapFactory" }
            }.getOrNull()
        } ?: run {
            streamProvider()?.use { fallback ->
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                    inMutable = false
                }
                BitmapFactory.decodeStream(fallback, null, opts)
            }
        } ?: return DecodeOutcome(null, skipReason ?: "Decode failed")

        val argb = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
        }
        // The models see RGB only and give back opaque pixels, so a transparent area would come out black.
        if (argb.hasAlpha() && argb.hasTransparentPixel()) {
            argb.recycle()
            return DecodeOutcome(null, "Skipped (transparent image)")
        }
        return DecodeOutcome(argb)
    }

    /** Whether any pixel is less than opaque, read a row at a time. */
    private fun Bitmap.hasTransparentPixel(): Boolean {
        val row = IntArray(width)
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            if (row.any { (it ushr 24) != 0xFF }) return true
        }
        return false
    }

    private fun prefillNearest2x(
        srcBitmap: Bitmap,
        scale: Int,
        outRgba: ByteBuffer,
    ) {
        val srcW = srcBitmap.width
        val srcH = srcBitmap.height
        val outW = srcW * scale
        val srcRow = IntArray(srcW)
        val rowBytes = ByteArray(outW * 4)
        outRgba.clear()
        for (sy in 0 until srcH) {
            srcBitmap.getPixels(srcRow, 0, srcW, 0, sy, srcW, 1)
            var dst = 0
            for (sx in 0 until srcW) {
                val px = srcRow[sx]
                val r = ((px ushr 16) and 0xFF).toByte()
                val g = ((px ushr 8) and 0xFF).toByte()
                val b = (px and 0xFF).toByte()
                for (k in 0 until scale) {
                    rowBytes[dst++] = r
                    rowBytes[dst++] = g
                    rowBytes[dst++] = b
                    rowBytes[dst++] = 0xFF.toByte()
                }
            }
            for (k in 0 until scale) {
                outRgba.put(rowBytes)
            }
        }
        outRgba.rewind()
    }

    companion object {
        /** The app's upscaler, or null where a screen is drawn without the app, as in its own tests. */
        fun from(context: Context): ImageEnhancer? =
            ((context.applicationContext as? GraphProvider<*>)?.graph as? AppGraph)?.imageEnhancer

        const val TALL_STRIP_THRESHOLD = 2200
        const val PROGRESSIVE_BAND_TILE_ROWS = 6
        const val MAX_LIVE_OUTPUT_PIXELS = 42_000_000L
        const val MAX_BATCH_OUTPUT_PIXELS = 64_000_000L
        private const val WEBP_MAX_DIM = 16_383
        private const val IDLE_UNLOAD_SECONDS = 15L
    }
}
