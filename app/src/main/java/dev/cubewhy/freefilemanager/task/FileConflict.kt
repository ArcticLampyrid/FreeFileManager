package dev.cubewhy.freefilemanager.task

import dev.cubewhy.freefilemanager.vfs.VfsNode
import kotlinx.coroutines.CompletableDeferred

enum class ConflictAction {
    OVERWRITE,
    SKIP,
    AUTO_RENAME,
    CUSTOM_RENAME,
    KEEP_NEWER,
    SKIP_IF_IDENTICAL
}

data class ConflictDecision(
    val action: ConflictAction,
    val applyToAll: Boolean = false,
    val customName: String? = null
)

data class ConflictPrompt(
    val source: VfsNode,
    val destination: VfsNode,
    val suggestedAutoRename: String,
    val contentDiffersNote: Boolean = false,
    val allowSkipIfIdentical: Boolean = true,
    val allowKeepNewer: Boolean = true,
    internal val deferred: CompletableDeferred<ConflictDecision>
) {
    val isDirConflict: Boolean
        get() = source.isRealDirectory && destination.isRealDirectory

    val isTypeMismatch: Boolean
        get() = source.isRealDirectory != destination.isRealDirectory
}

private val VfsNode.isRealDirectory: Boolean
    get() = isDirectory && !isSymlink

sealed interface ResolvedConflict {
    data object Skip : ResolvedConflict
    data object Overwrite : ResolvedConflict
    data class Rename(val newName: String) : ResolvedConflict
}

class ConflictSession {
    private var batchPolicy: ConflictAction? = null

    suspend fun resolve(
        source: VfsNode,
        destination: VfsNode,
        suggestedAutoRename: String,
        allowSkipIfIdentical: Boolean = true,
        allowKeepNewer: Boolean = true,
        isIdentical: suspend () -> Boolean
    ): ResolvedConflict {
        val isTypeMismatch = source.isRealDirectory != destination.isRealDirectory

        fun ConflictAction.isAllowed(): Boolean =
            !(isTypeMismatch && !isAllowedOnTypeMismatch()) && when (this) {
                ConflictAction.SKIP_IF_IDENTICAL -> allowSkipIfIdentical
                ConflictAction.KEEP_NEWER -> allowKeepNewer
                else -> true
            }

        var pendingPolicy = batchPolicy?.takeIf { it.isAllowed() }
        var contentDiffersNote = false

        while (true) {
            val decision = if (pendingPolicy != null) {
                ConflictDecision(action = pendingPolicy, applyToAll = true)
            } else {
                FileTaskManager.requestConflictDecision(
                    source = source,
                    destination = destination,
                    suggestedAutoRename = suggestedAutoRename,
                    contentDiffersNote = contentDiffersNote,
                    allowSkipIfIdentical = allowSkipIfIdentical,
                    allowKeepNewer = allowKeepNewer
                )
            }

            if (!decision.action.isAllowed()) {
                pendingPolicy = null
                continue
            }

            if (decision.applyToAll && decision.action != ConflictAction.CUSTOM_RENAME) {
                batchPolicy = decision.action
            }

            when (decision.action) {
                ConflictAction.OVERWRITE -> return ResolvedConflict.Overwrite
                ConflictAction.SKIP -> return ResolvedConflict.Skip
                ConflictAction.AUTO_RENAME -> return ResolvedConflict.Rename(suggestedAutoRename)
                ConflictAction.CUSTOM_RENAME -> {
                    val trimmed = decision.customName?.trim().orEmpty()
                    if (trimmed.isNotEmpty()) {
                        return ResolvedConflict.Rename(trimmed)
                    }
                    pendingPolicy = null
                }
                ConflictAction.KEEP_NEWER -> {
                    return if (source.lastModified > destination.lastModified) {
                        ResolvedConflict.Overwrite
                    } else {
                        ResolvedConflict.Skip
                    }
                }
                ConflictAction.SKIP_IF_IDENTICAL -> {
                    if (isIdentical()) {
                        return ResolvedConflict.Skip
                    }
                    pendingPolicy = null
                    contentDiffersNote = true
                }
            }
        }
    }

    private fun ConflictAction.isAllowedOnTypeMismatch(): Boolean = when (this) {
        ConflictAction.SKIP,
        ConflictAction.AUTO_RENAME,
        ConflictAction.CUSTOM_RENAME -> true
        ConflictAction.OVERWRITE,
        ConflictAction.KEEP_NEWER,
        ConflictAction.SKIP_IF_IDENTICAL -> false
    }
}