package com.example.data.cloud

import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "CloudSyncQueue"

sealed interface CloudEvent {
    data object Syncing : CloudEvent
    data object Synced : CloudEvent
    data class Failed(val message: String) : CloudEvent
}

/**
 * Runs Firestore writes one after another in the background so the UI (and photo ingestion) never
 * waits for the network. Every write has a timeout; a project whose write failed is remembered as
 * "dirty" (persisted across restarts) so that:
 *  - snapshots coming back from the cloud never overwrite its newer local data, and
 *  - a later full re-upload ([retry]) can bring the cloud copy up to date.
 */
class CloudSyncQueue(
    private val prefs: SharedPreferences,
    private val scope: CoroutineScope,
    private val opTimeoutMs: Long = 25_000L,
) {
    private class Op(val projectId: String, val label: String, val block: suspend () -> Result<Unit>)

    private val channel = Channel<Op>(Channel.UNLIMITED)
    private val pending = ConcurrentHashMap<String, Int>()
    private val _events = MutableSharedFlow<CloudEvent>(replay = 1, extraBufferCapacity = 32)
    val events: SharedFlow<CloudEvent> = _events.asSharedFlow()

    @Volatile
    var onRecovered: (() -> Unit)? = null

    init {
        scope.launch {
            for (op in channel) run(op)
        }
    }

    fun enqueue(projectId: String, label: String, block: suspend () -> Result<Unit>) {
        pending.merge(projectId, 1, Int::plus)
        _events.tryEmit(CloudEvent.Syncing)
        channel.trySend(Op(projectId, label, block))
    }

    /** True while the project has queued writes or unsynced local changes. */
    fun isLocallyAhead(projectId: String): Boolean =
        (pending[projectId] ?: 0) > 0 || projectId in dirtyProjects() || projectId in pendingDeletes()

    fun dirtyProjects(): Set<String> = prefs.getStringSet(KEY_DIRTY, emptySet())?.toSet() ?: emptySet()

    fun pendingDeletes(): Set<String> = prefs.getStringSet(KEY_DELETED, emptySet())?.toSet() ?: emptySet()

    fun markDirty(projectId: String) = updateSet(KEY_DIRTY) { it + projectId }

    fun clearDirty(projectId: String) = updateSet(KEY_DIRTY) { it - projectId }

    fun markDeleted(projectId: String) {
        updateSet(KEY_DELETED) { it + projectId }
        clearDirty(projectId)
    }

    fun clearDeleted(projectId: String) = updateSet(KEY_DELETED) { it - projectId }

    private val setLock = Any()

    private fun updateSet(key: String, transform: (Set<String>) -> Set<String>) {
        synchronized(setLock) {
            val current = prefs.getStringSet(key, emptySet())?.toSet() ?: emptySet()
            prefs.edit().putStringSet(key, transform(current)).apply()
        }
    }

    private suspend fun run(op: Op) {
        val result = try {
            withTimeoutOrNull(opTimeoutMs) { op.block() }
                ?: Result.failure(IllegalStateException("Firebase no respondió a tiempo. Los cambios quedan guardados en el dispositivo."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        val left = pending.compute(op.projectId) { _, v -> ((v ?: 1) - 1).takeIf { it > 0 } } ?: 0
        if (result.isSuccess) {
            val hadProblems = dirtyProjects().isNotEmpty() || pendingDeletes().isNotEmpty()
            if (pending.isEmpty()) _events.tryEmit(CloudEvent.Synced)
            if (hadProblems && left == 0) onRecovered?.invoke()
        } else {
            val error = result.exceptionOrNull()
            Log.w(TAG, "Fallo de sincronización (${op.label}) en ${op.projectId}", error)
            if (op.projectId.isNotBlank()) markDirty(op.projectId)
            _events.tryEmit(
                CloudEvent.Failed(
                    error?.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "No se pudo sincronizar con Firebase. Los cambios quedan guardados en el dispositivo."
                )
            )
        }
    }

    companion object {
        private const val KEY_DIRTY = "dirty_projects"
        private const val KEY_DELETED = "pending_project_deletes"
    }
}
