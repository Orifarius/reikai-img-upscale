package reikai.reader.upscale

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import ca.mpreg.imagedecoder.ImageDecoder
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import logcat.LogPriority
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
    private val readerPreferences: ReaderPreferences,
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
     * Callbacks delivered from the worker thread for a single live reader upscale request.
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
        fun onSkippedOrFailed(reason: String) {}
    }

    class RequestHandle internal constructor(
        private val job: QueuedJob,
        private val onCancel: (QueuedJob) -> Unit,
    ) {
        fun cancel() {
            if (job.cancelled.compareAndSet(false, true)) {
                onCancel(job)
            }
        }
    }

    internal class BatchSpec(
        val chapterId: Long,
        val chapterName: String,
        val pageIndex: Int,
        val totalPages: Int,
        val writeOutput: (extension: String, writer: (OutputStream) -> Boolean) -> Boolean,
        val onTileProgress: (doneTiles: Int, totalTiles: Int) -> Unit,
        val deferred: CompletableDeferred<BatchOutputResult?>,
    )

    internal class QueuedJob(
        val key: String,
        val label: String,
        val priority: Priority,
        val sequence: Long,
        val streamProvider: () -> InputStream?,
        val listener: Listener,
        val batch: BatchSpec? = null,
    ) : Comparable<QueuedJob> {
        val cancelled = AtomicBoolean(false)
        val preempted = AtomicBoolean(false)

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
        if (!readerPreferences.upscaleEnabled.get()) return false
        if (!probeBackend().available) return false
        return resolveSelectedModel() != null
    }

    /** True when the NPU backend and a compiled download model are ready (independent of live reader toggle). */
    fun isReadyForBatchUpscale(): Boolean {
        if (!probeBackend().available) return false
        return resolveDownloadModel() != null
    }

    fun resolveSelectedModel(): Pair<UpscaleModelSpec, File>? {
        val prefId = readerPreferences.upscaleModelId.get()
        return modelStore.resolveModel(prefId)
    }

    fun resolveDownloadModel(): Pair<UpscaleModelSpec, File>? {
        val prefId = readerPreferences.upscaleDownloadModelId.get()
        return modelStore.resolveModel(prefId)
    }

    fun getCachedFile(sourceKey: String): File? {
        if (!readerPreferences.upscaleEnabled.get()) return null
        val (spec, modelFile) = resolveSelectedModel() ?: return null
        val key = cache.cacheKey(sourceKey, spec.id, modelFile.length())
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

    fun enqueue(
        sourceKey: String,
        label: String,
        priority: Priority,
        streamProvider: () -> InputStream?,
        listener: Listener,
    ): RequestHandle {
        val job = QueuedJob(
            key = sourceKey,
            label = label,
            priority = priority,
            sequence = seqGen.incrementAndGet(),
            streamProvider = streamProvider,
            listener = listener,
        )

        synchronized(lock) {
            val running = activeJob
            if (running != null && !running.cancelled.get() && running.key == sourceKey) {
                return RequestHandle(running) {}
            }

            pendingByKey[sourceKey]?.let { existing ->
                if (existing.priority.rank <= priority.rank) {
                    return RequestHandle(existing) {}
                }
                existing.cancelled.set(true)
                queue.remove(existing)
            }
            pendingByKey[sourceKey] = job
            queue.offer(job)

            if (priority == Priority.VISIBLE) {
                activeJob?.takeIf { it.priority != Priority.VISIBLE && it.key != sourceKey }?.let { runningJob ->
                    if (runningJob.priority == Priority.DOWNLOAD_BATCH) {
                        runningJob.preempted.set(true)
                    }
                    runningJob.cancelled.set(true)
                }
            }
        }

        return RequestHandle(job) { cancelledJob ->
            synchronized(lock) {
                if (pendingByKey[cancelledJob.key] === cancelledJob) {
                    pendingByKey.remove(cancelledJob.key)
                }
                queue.remove(cancelledJob)
            }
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
            activeJob?.cancelled?.set(true)
            if (unloadModel) {
                unloadRequested = true
            }
            queued
        }
        dropped.forEach { it.listener.onSkippedOrFailed("Cancelled") }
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

            val wanted = !job.cancelled.get() && job.listener.isStillWanted()
            val accepted = synchronized(lock) {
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
            }
            if (!accepted) {
                job.listener.onSkippedOrFailed("Cancelled")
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
                val retry = !finishedNormally && job.preempted.get() && job.batch != null &&
                    job.listener.isStillWanted()
                synchronized(lock) {
                    if (activeJob === job) {
                        activeJob = null
                    }
                    if (retry) {
                        val retryJob = QueuedJob(
                            key = job.key,
                            label = job.label,
                            priority = job.priority,
                            sequence = job.sequence,
                            streamProvider = job.streamProvider,
                            listener = job.listener,
                            batch = job.batch,
                        )
                        pendingByKey[retryJob.key] = retryJob
                        queue.offer(retryJob)
                    }
                }
                if (!finishedNormally && !retry) {
                    job.listener.onSkippedOrFailed("Cancelled")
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

        val resolved = resolveDownloadModel() ?: run {
            batch.deferred.complete(null)
            return true
        }
        val (spec, modelFile) = resolved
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

            val maxWidth = readerPreferences.upscaleMaxInputWidth.get()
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
        if (!readerPreferences.upscaleEnabled.get()) return false
        val isCancelled = { job.cancelled.get() || !job.listener.isStillWanted() }
        if (isCancelled()) return false

        val resolved = resolveSelectedModel()
        if (resolved == null) {
            _status.value = Status.Skipped("No model installed")
            job.listener.onSkippedOrFailed("No model installed")
            return true
        }
        val (spec, modelFile) = resolved

        val cacheKey = cache.cacheKey(job.key, spec.id, modelFile.length())
        cache.getFile(cacheKey)?.let { cachedFile ->
            if (!isCancelled()) {
                _status.value = Status.Done("Loaded from cache (${spec.displayName})")
                job.listener.onCachedFileReady(cachedFile)
                return true
            }
            return false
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

            val maxWidth = readerPreferences.upscaleMaxInputWidth.get()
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
        return DecodeOutcome(argb)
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
        const val TALL_STRIP_THRESHOLD = 2200
        const val PROGRESSIVE_BAND_TILE_ROWS = 6
        const val MAX_LIVE_OUTPUT_PIXELS = 42_000_000L
        const val MAX_BATCH_OUTPUT_PIXELS = 64_000_000L
        private const val WEBP_MAX_DIM = 16_383
        private const val IDLE_UNLOAD_SECONDS = 15L
    }
}
