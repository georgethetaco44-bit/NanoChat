package dev.nanochat.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Ref-counted pool of model clients keyed by `(NanoMode, Channel)`.
 *
 * Probing PREVIEW availability happens outside [mutex], and [release] defers closing any
 * client that still has active users until its last [withClient] call finishes.
 */
internal class ClientPool<M>(
    private val createModel: (NanoMode, Channel) -> M,
    private val isPreviewAvailable: suspend (M) -> Boolean,
    private val closeModel: (M) -> Unit,
) {
    class Entry<M>(
        val mode: NanoMode,
        val channel: Channel,
        val model: M,
    ) {
        @Volatile
        var info: ModelInfo? = null
        internal var activeUsers: Int = 0
        internal var pendingClose: Boolean = false
        internal var closed: Boolean = false
    }

    private val mutex = Mutex()
    private val clients = mutableMapOf<Pair<NanoMode, Channel>, Entry<M>>()
    private val previewUnavailable = mutableSetOf<NanoMode>()

    suspend fun <T> withClient(
        mode: NanoMode,
        preferPreview: Boolean,
        refreshPreviewProbe: Boolean = false,
        block: suspend (Entry<M>) -> T,
    ): T {
        val entry = acquire(mode, preferPreview, refreshPreviewProbe)
        try {
            return block(entry)
        } finally {
            withContext(NonCancellable) {
                releaseUse(entry)
            }
        }
    }

    suspend fun release(keep: NanoMode?) {
        val toClose = mutableListOf<M>()
        mutex.withLock {
            val it = clients.entries.iterator()
            while (it.hasNext()) {
                val (key, entry) = it.next()
                if (key.first != keep) {
                    it.remove()
                    entry.pendingClose = true
                    if (entry.activeUsers == 0 && !entry.closed) {
                        entry.closed = true
                        toClose += entry.model
                    }
                }
            }
            if (keep == null) {
                previewUnavailable.clear()
            } else {
                previewUnavailable.removeAll { it != keep }
            }
        }
        toClose.forEach(closeModel)
    }

    private suspend fun acquire(
        mode: NanoMode,
        preferPreview: Boolean,
        refreshPreviewProbe: Boolean,
    ): Entry<M> {
        var shouldProbePreview = false
        val existing: Entry<M>? = mutex.withLock {
            if (refreshPreviewProbe && preferPreview) {
                previewUnavailable.remove(mode)
            }
            if (preferPreview && mode !in previewUnavailable) {
                val preview = clients[mode to Channel.PREVIEW]
                if (preview != null) {
                    preview.activeUsers++
                    return@withLock preview
                }
                shouldProbePreview = true
                null
            } else {
                val stable = clients[mode to Channel.STABLE]
                if (stable != null) {
                    stable.activeUsers++
                    return@withLock stable
                }
                null
            }
        }
        if (existing != null) return existing

        if (shouldProbePreview) {
            val preview = createModel(mode, Channel.PREVIEW)
            val available = try {
                isPreviewAvailable(preview)
            } catch (e: CancellationException) {
                closeModel(preview)
                throw e
            } catch (_: Throwable) {
                false
            }
            if (available) {
                var duplicateToClose: M? = null
                val entry = mutex.withLock {
                    previewUnavailable.remove(mode)
                    val winner = clients[mode to Channel.PREVIEW]
                    if (winner != null) {
                        winner.activeUsers++
                        duplicateToClose = preview
                        winner
                    } else {
                        Entry(mode, Channel.PREVIEW, preview).also {
                            it.activeUsers = 1
                            clients[mode to Channel.PREVIEW] = it
                        }
                    }
                }
                duplicateToClose?.let(closeModel)
                return entry
            } else {
                closeModel(preview)
                mutex.withLock {
                    previewUnavailable.add(mode)
                }
            }
        }

        val existingStable = mutex.withLock {
            clients[mode to Channel.STABLE]?.also { it.activeUsers++ }
        }
        if (existingStable != null) return existingStable

        val stable = createModel(mode, Channel.STABLE)
        var duplicateToClose: M? = null
        val entry = mutex.withLock {
            val winner = clients[mode to Channel.STABLE]
            if (winner != null) {
                winner.activeUsers++
                duplicateToClose = stable
                winner
            } else {
                Entry(mode, Channel.STABLE, stable).also {
                    it.activeUsers = 1
                    clients[mode to Channel.STABLE] = it
                }
            }
        }
        duplicateToClose?.let(closeModel)
        return entry
    }

    private suspend fun releaseUse(entry: Entry<M>) {
        var shouldClose = false
        mutex.withLock {
            entry.activeUsers--
            if (entry.activeUsers == 0 && entry.pendingClose && !entry.closed) {
                entry.closed = true
                shouldClose = true
            }
        }
        if (shouldClose) {
            closeModel(entry.model)
        }
    }
}
