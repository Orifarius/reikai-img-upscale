package reikai.reader.upscale

import eu.kanade.tachiyomi.data.download.model.Download
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update

/**
 * The downloader's chapters whose pages are in, waiting to be upscaled. The NPU does one page at a time, so
 * chapters upscaled side by side only finish later, all of them: they take turns, in the order of [queue].
 */
class UpscaleTurns(private val queue: StateFlow<List<Download>>) {

    /** A chapter's turn: [finish] upscales and saves [download]. */
    class Turn(val download: Download, val finish: suspend () -> Unit)

    private val waiting = MutableStateFlow<List<Turn>>(emptyList())

    fun add(download: Download, finish: suspend () -> Unit) {
        download.isUpscaling = true
        waiting.update { it + Turn(download, finish) }
    }

    /** Waits for a chapter to be ready and takes it out. */
    suspend fun next(): Turn {
        val turn = combine(queue, waiting) { queue, waiting ->
            queue.firstNotNullOfOrNull { download -> waiting.find { it.download == download } }
        }
            .filterNotNull()
            .first()
        waiting.update { it - turn }
        return turn
    }

    /** Forgets every chapter handed over, so that a new run of the downloader picks the chapters up again. */
    fun clear() {
        waiting.value = emptyList()
        queue.value.forEach { it.isUpscaling = false }
    }

    companion object {
        /** Emits once one of [downloads] is handed to the upscaler. */
        fun anyHandedOver(downloads: List<Download>): Flow<Boolean> =
            downloads.map { it.isUpscalingFlow }.merge().filter { it }
    }
}
