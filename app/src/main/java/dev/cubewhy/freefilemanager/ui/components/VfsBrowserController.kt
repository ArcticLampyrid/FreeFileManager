package dev.cubewhy.freefilemanager.ui.components

import android.os.Environment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.cubewhy.freefilemanager.archive.ArchivePasswordCancelledException
import dev.cubewhy.freefilemanager.ui.state.HighlightRequest
import dev.cubewhy.freefilemanager.ui.state.PaneState
import dev.cubewhy.freefilemanager.ui.state.ScrollPosition
import dev.cubewhy.freefilemanager.ui.state.SortMode
import dev.cubewhy.freefilemanager.vfs.VfsManager
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.vfs.remote.RemoteVfsProvider
import dev.cubewhy.freefilemanager.vfs.remote.SshAuthCancelledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

fun sortVfsEntries(entries: List<VfsNode>, mode: SortMode): List<VfsNode> {
    val comparator = when (mode) {
        SortMode.NAME_ASC -> compareBy<VfsNode> { !it.isDirectory }
            .thenBy { it.name.lowercase(Locale.US) }

        SortMode.NAME_DESC -> compareBy<VfsNode> { !it.isDirectory }
            .thenByDescending { it.name.lowercase(Locale.US) }

        SortMode.SIZE_DESC -> compareBy<VfsNode> { !it.isDirectory }
            .thenByDescending { it.size }

        SortMode.DATE_DESC -> compareBy<VfsNode> { !it.isDirectory }
            .thenByDescending { it.lastModified }
    }
    return entries.sortedWith(comparator)
}

@Stable
class VfsBrowserController(
    initialDir: VfsUri,
    initialShowHidden: Boolean,
    initialSortMode: SortMode,
    private val vfsManager: VfsManager,
    private val scope: CoroutineScope,
    instanceId: Int = 200
) {
    var pane by mutableStateOf(PaneState(instanceId = instanceId, uri = initialDir))
        private set

    var showHidden by mutableStateOf(initialShowHidden)
        private set

    var sortMode by mutableStateOf(initialSortMode)
        private set

    private val scrollPositions = object : LinkedHashMap<VfsUri, ScrollPosition>(64, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<VfsUri, ScrollPosition>?
        ): Boolean = size > 128
    }

    private var refreshJob: Job? = null
    private var refreshToken = 0L

    val isBusy: Boolean
        get() = pane.isLoading || pane.isNavigating || pane.isRefreshing

    fun canNavigateUp(): Boolean = vfsManager.parentOf(pane.uri) != null

    fun navigate(
        uri: VfsUri,
        recordHistory: Boolean = true,
        highlightUri: VfsUri? = null,
        restoreScroll: Boolean = false
    ) {
        val highlights = setOfNotNull(highlightUri)
        val current = pane.uri
        if (current == uri) {
            refresh(showSpinner = false, highlightUris = highlights)
            return
        }

        val nextBack = if (recordHistory) (pane.backStack + current).takeLast(50) else pane.backStack
        val targetScroll = if (restoreScroll && highlightUri == null) {
            scrollPositions[uri] ?: ScrollPosition()
        } else {
            ScrollPosition()
        }

        pane = pane.copy(
            uri = uri,
            backStack = nextBack,
            forwardStack = if (recordHistory) emptyList() else pane.forwardStack,
            isLoading = true,
            isNavigating = true,
            selectedUris = emptySet(),
            highlightRequest = null,
            initialScroll = targetScroll,
            error = null
        )
        refresh(showSpinner = false, isNavigation = true, highlightUris = highlights)
    }

    fun navigateBack() {
        val prev = pane.backStack.lastOrNull() ?: return
        val targetScroll = scrollPositions[prev] ?: ScrollPosition()
        pane = pane.copy(
            uri = prev,
            backStack = pane.backStack.dropLast(1),
            forwardStack = (pane.forwardStack + pane.uri).takeLast(50),
            isLoading = true,
            isNavigating = true,
            selectedUris = emptySet(),
            highlightRequest = null,
            initialScroll = targetScroll,
            error = null
        )
        refresh(showSpinner = false, isNavigation = true)
    }

    fun navigateForward() {
        val next = pane.forwardStack.lastOrNull() ?: return
        val targetScroll = scrollPositions[next] ?: ScrollPosition()
        pane = pane.copy(
            uri = next,
            backStack = (pane.backStack + pane.uri).takeLast(50),
            forwardStack = pane.forwardStack.dropLast(1),
            isLoading = true,
            isNavigating = true,
            selectedUris = emptySet(),
            highlightRequest = null,
            initialScroll = targetScroll,
            error = null
        )
        refresh(showSpinner = false, isNavigation = true)
    }

    fun navigateUp() {
        val parent = vfsManager.parentOf(pane.uri) ?: return
        navigate(parent, recordHistory = true, restoreScroll = true)
    }

    fun refresh(
        showSpinner: Boolean = true,
        isNavigation: Boolean = false,
        highlightUris: Set<VfsUri> = emptySet()
    ) {
        val targetUri = pane.uri
        val token = ++refreshToken
        refreshJob?.cancel()

        pane = pane.copy(
            isRefreshing = showSpinner || pane.isRefreshing,
            isLoading = true,
            isNavigating = isNavigation || pane.isNavigating
        )

        refreshJob = scope.launch {
            runCatching {
                val raw = vfsManager.list(targetUri)
                val filtered = if (showHidden) raw else raw.filterNot { it.name.startsWith(".") }
                val sorted = sortVfsEntries(filtered, sortMode)
                val parentUri = vfsManager.parentOf(targetUri)
                if (parentUri != null) {
                    listOf(VfsNode(parentUri, "..", isDirectory = true, isParentEntry = true)) + sorted
                } else {
                    sorted
                }
            }.onSuccess { entries ->
                if (refreshToken != token || pane.uri != targetUri) return@onSuccess
                val validUris = entries.map { it.uri }.toSet()
                val matchedHighlights = highlightUris.intersect(validUris)
                pane = pane.copy(
                    entriesUri = targetUri,
                    entries = entries,
                    isRefreshing = false,
                    isLoading = false,
                    isNavigating = false,
                    highlightRequest = if (matchedHighlights.isNotEmpty()) {
                        HighlightRequest(matchedHighlights)
                    } else {
                        pane.highlightRequest
                    },
                    error = null
                )
            }.onFailure { err ->
                if (err is ArchivePasswordCancelledException || err is SshAuthCancelledException) {
                    if (refreshToken != token) return@onFailure
                    val prev = pane.backStack.lastOrNull()
                    if (isNavigation && prev != null) {
                        navigateBack()
                    } else {
                        pane = pane.copy(isRefreshing = false, isLoading = false, isNavigating = false)
                    }
                    return@onFailure
                }
                if (err is CancellationException) throw err
                if (refreshToken != token || pane.uri != targetUri) return@onFailure

                val parentUri = vfsManager.parentOf(targetUri)
                val fallback = if (parentUri != null) {
                    listOf(VfsNode(parentUri, "..", isDirectory = true, isParentEntry = true))
                } else {
                    emptyList()
                }
                pane = pane.copy(
                    entriesUri = targetUri,
                    entries = fallback,
                    isRefreshing = false,
                    isLoading = false,
                    isNavigating = false,
                    error = err.message ?: "Error"
                )
            }
        }
    }

    fun cancelLoading() {
        if (!isBusy) return
        refreshJob?.cancel()
        refreshJob = null
        refreshToken++

        val shouldRevertUri = pane.isNavigating && pane.uri != pane.entriesUri
        val nextBackStack =
            if (shouldRevertUri && pane.backStack.lastOrNull() == pane.entriesUri) {
                pane.backStack.dropLast(1)
            } else {
                pane.backStack
            }
        pane = pane.copy(
            uri = if (shouldRevertUri) pane.entriesUri else pane.uri,
            backStack = nextBackStack,
            isLoading = false,
            isNavigating = false,
            isRefreshing = false
        )
    }

    fun goToPath(rawInput: String, onNotFound: () -> Unit = {}) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return

        val currentUri = pane.uri
        val storageRoot = Environment.getExternalStorageDirectory().absolutePath
        val targetUri = when {
            trimmed.contains("://") -> VfsUri.parse(trimmed)
            trimmed == "~" -> VfsUri.local(storageRoot)
            RemoteVfsProvider.tryResolveDisplayPath(trimmed, currentUri) != null ->
                RemoteVfsProvider.tryResolveDisplayPath(trimmed, currentUri)!!

            trimmed.startsWith("~/") -> VfsUri.local("$storageRoot/${trimmed.removePrefix("~/")}")
            trimmed.startsWith("/") -> VfsUri.local(File(trimmed).absolutePath)
            currentUri.scheme == VfsUri.SCHEME_LOCAL ->
                VfsUri.local(File(currentUri.path, trimmed).absolutePath)

            else -> {
                val segments = vfsManager.parseRelativeSegments(trimmed)
                segments?.fold(currentUri) { acc, seg -> vfsManager.resolve(acc, seg) }
                    ?: VfsUri.local(trimmed)
            }
        }

        scope.launch {
            val node = runCatching { vfsManager.stat(targetUri) }.getOrNull()
            if (node == null) {
                val exists = runCatching { vfsManager.exists(targetUri) }.getOrDefault(false)
                if (!exists) {
                    onNotFound()
                    return@launch
                }
                navigate(targetUri, recordHistory = true)
                return@launch
            }

            if (node.isDirectory) {
                navigate(targetUri, recordHistory = true)
            } else {
                val parent = vfsManager.parentOf(targetUri)
                if (parent != null) {
                    navigate(parent, recordHistory = true, highlightUri = targetUri)
                }
            }
        }
    }

    fun toggleShowHidden() {
        showHidden = !showHidden
        refresh(showSpinner = false)
    }

    fun updateSortMode(mode: SortMode) {
        sortMode = mode
        refresh(showSpinner = false)
    }

    fun clearHighlight() {
        pane = pane.copy(highlightRequest = null)
    }

    fun saveScrollPosition(uri: VfsUri, index: Int, offset: Int) {
        scrollPositions[uri] = ScrollPosition(index, offset)
    }

    fun dispose() {
        refreshJob?.cancel()
        refreshJob = null
    }
}

@Composable
fun rememberVfsBrowserController(
    initialDir: VfsUri,
    showHidden: Boolean,
    vfsManager: VfsManager,
    initialSortMode: SortMode = SortMode.NAME_ASC
): VfsBrowserController {
    val scope = rememberCoroutineScope()
    val controller = remember(initialDir, vfsManager) {
        VfsBrowserController(
            initialDir = initialDir,
            initialShowHidden = showHidden,
            initialSortMode = initialSortMode,
            vfsManager = vfsManager,
            scope = scope
        )
    }

    LaunchedEffect(controller) {
        controller.refresh(showSpinner = false)
    }

    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }

    return controller
}