package dev.cubewhy.freefilemanager.task

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.cubewhy.freefilemanager.archive.ArchivePasswordManager
import dev.cubewhy.freefilemanager.archive.OperationProgress
import dev.cubewhy.freefilemanager.vfs.VfsNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ActiveTaskState(
    val title: String,
    val currentItem: String = "",
    val completedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val completedItems: Int = 0,
    val totalItems: Int = 0,
    val isIndeterminate: Boolean = true,
    val isHidden: Boolean = false
) {
    val progressFraction: Float
        get() = when {
            totalBytes > 0L -> (completedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            totalItems > 0 -> (completedItems.toFloat() / totalItems.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }

    val progressPercent: Int
        get() = (progressFraction * 100).toInt().coerceIn(0, 100)
}

object FileTaskManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null

    private val _taskState = MutableStateFlow<ActiveTaskState?>(null)
    val taskState: StateFlow<ActiveTaskState?> = _taskState.asStateFlow()

    private val _isAppInForeground = MutableStateFlow(true)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    private val _pendingConflict = MutableStateFlow<ConflictPrompt?>(null)
    val pendingConflict: StateFlow<ConflictPrompt?> = _pendingConflict.asStateFlow()

    fun setAppForeground(inForeground: Boolean) {
        _isAppInForeground.value = inForeground
    }

    fun hideDialog() {
        _taskState.update { it?.copy(isHidden = true) }
    }

    fun showDialog() {
        _taskState.update { it?.copy(isHidden = false) }
    }

    fun cancelCurrentTask() {
        _pendingConflict.value?.deferred?.cancel()
        _pendingConflict.value = null
        ArchivePasswordManager.cancelPrompt()
        currentJob?.cancel()
    }

    fun launchTask(
        context: Context,
        title: String,
        onComplete: () -> Unit,
        onError: (Throwable) -> Unit,
        onCancelled: () -> Unit,
        block: suspend (updateProgress: (OperationProgress) -> Unit) -> Unit
    ) {
        if (currentJob?.isActive == true) return
        val appContext = context.applicationContext

        _taskState.value = ActiveTaskState(title = title, isIndeterminate = true, isHidden = false)
        runCatching {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, FileOperationService::class.java)
            )
        }

        currentJob = scope.launch {
            try {
                block { progress ->
                    if (currentJob?.isActive != true) return@block
                    _taskState.update { state ->
                        state?.copy(
                            currentItem = progress.currentItem,
                            completedBytes = progress.completedBytes,
                            totalBytes = progress.totalBytes,
                            completedItems = progress.completedItems,
                            totalItems = progress.totalItems,
                            isIndeterminate = progress.totalBytes <= 0L && progress.totalItems <= 0
                        )
                    }
                }
                _taskState.value = null
                onComplete()
            } catch (_: CancellationException) {
                _taskState.value = null
                onCancelled()
            } catch (t: Throwable) {
                _taskState.value = null
                onError(t)
            }
        }
    }

    suspend fun requestConflictDecision(
        source: VfsNode,
        destination: VfsNode,
        suggestedAutoRename: String,
        contentDiffersNote: Boolean = false,
        allowSkipIfIdentical: Boolean = true,
        allowKeepNewer: Boolean = true
    ): ConflictDecision {
        val deferred = CompletableDeferred<ConflictDecision>()
        _pendingConflict.value = ConflictPrompt(
            source = source,
            destination = destination,
            suggestedAutoRename = suggestedAutoRename,
            contentDiffersNote = contentDiffersNote,
            allowSkipIfIdentical = allowSkipIfIdentical,
            allowKeepNewer = allowKeepNewer,
            deferred = deferred
        )
        return try {
            deferred.await()
        } finally {
            _pendingConflict.value = null
        }
    }

    fun submitConflictDecision(decision: ConflictDecision) {
        val prompt = _pendingConflict.value ?: return
        _pendingConflict.value = null
        prompt.deferred.complete(decision)
    }
}