package dev.cubewhy.freefilemanager.picker

import android.app.Application
import android.content.Context
import android.os.Environment
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Usb
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cubewhy.freefilemanager.FreeFileManagerApp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.archive.ArchivePasswordCancelledException
import dev.cubewhy.freefilemanager.archive.ArchivePasswordManager
import dev.cubewhy.freefilemanager.backend.BackendMode
import dev.cubewhy.freefilemanager.editor.TextEditorOpener
import dev.cubewhy.freefilemanager.hex.HexViewerOpener
import dev.cubewhy.freefilemanager.search.SearchHistoryStore
import dev.cubewhy.freefilemanager.search.SearchHit
import dev.cubewhy.freefilemanager.search.SearchProgressState
import dev.cubewhy.freefilemanager.search.SearchRequest
import dev.cubewhy.freefilemanager.search.VfsSearchEngine
import dev.cubewhy.freefilemanager.ui.components.DirectoryPickerRoot
import dev.cubewhy.freefilemanager.ui.state.BackButtonBehavior
import dev.cubewhy.freefilemanager.ui.state.FileManagerViewModel
import dev.cubewhy.freefilemanager.ui.state.HighlightRequest
import dev.cubewhy.freefilemanager.ui.state.PaneState
import dev.cubewhy.freefilemanager.ui.state.ScrollPosition
import dev.cubewhy.freefilemanager.ui.state.SortMode
import dev.cubewhy.freefilemanager.vfs.ExternalStorageKind
import dev.cubewhy.freefilemanager.vfs.ExternalStorageMonitor
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.vfs.remote.RemoteVfsProvider
import dev.cubewhy.freefilemanager.vfs.remote.SshAuthCancelledException
import dev.cubewhy.freefilemanager.vfs.remote.protocols.SshAuthInteractionManager
import dev.cubewhy.freefilemanager.viewer.ArchiveOpener
import dev.cubewhy.freefilemanager.viewer.AudioPlayerOpener
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ImageViewerOpener
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import dev.cubewhy.freefilemanager.viewer.VideoPlayerOpener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.regex.PatternSyntaxException

data class VfsPickerUiState(
    val pane: PaneState,
    val storageRoots: List<DirectoryPickerRoot> = emptyList(),
    val sortMode: SortMode = SortMode.NAME_ASC,
    val showHidden: Boolean = false,
    val isMultiSelectMode: Boolean = false,
    val isFilterVisible: Boolean = false,
    val filterQuery: String = "",
    val showSortDialog: Boolean = false,
    val showGoToPathDialog: Boolean = false,
    val showSearch: Boolean = false,
    val searchHistory: List<String> = emptyList(),
    val searchProgress: SearchProgressState = SearchProgressState()
) {
    val displayedPane: PaneState
        get() {
            if (!isFilterVisible || filterQuery.isBlank()) return pane
            val q = filterQuery.trim()
            return pane.copy(
                entries = pane.entries.filter {
                    it.isParentEntry || it.name.contains(q, ignoreCase = true)
                }
            )
        }
}

class VfsPickerViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsPrefs =
        application.getSharedPreferences("ffm_settings", Context.MODE_PRIVATE)

    private val backButtonBehavior: BackButtonBehavior
        get() {
            val raw = settingsPrefs.getString(
                FileManagerViewModel.KEY_BACK_BUTTON_BEHAVIOR,
                BackButtonBehavior.HISTORY_STACK.name
            )
            return runCatching { BackButtonBehavior.valueOf(raw ?: "") }
                .getOrDefault(BackButtonBehavior.HISTORY_STACK)
        }

    private val container = FreeFileManagerApp.container(application)
    val vfsManager = container.vfsManager
    val archiveRegistry = container.archiveRegistry

    val fileOpenerRegistry = FileOpenerRegistry().apply {
        register(TextEditorOpener)
        register(HexViewerOpener)
        register(ImageViewerOpener)
        register(AudioPlayerOpener)
        register(VideoPlayerOpener)
        register(ArchiveOpener(archiveRegistry))
    }

    val thumbnailLoader = ThumbnailLoader(
        context = application,
        vfsManager = vfsManager,
        openerRegistry = fileOpenerRegistry
    )

    private val searchEngine = VfsSearchEngine(vfsManager)
    private val searchHistoryStore = SearchHistoryStore(application)

    val pendingArchivePassword = ArchivePasswordManager.pendingPrompt
    val sshAuthSession = SshAuthInteractionManager.session

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val initialUri = VfsUri.local(Environment.getExternalStorageDirectory().absolutePath)
    private val _uiState = MutableStateFlow(
        VfsPickerUiState(
            pane = PaneState(instanceId = 100, uri = initialUri),
            searchHistory = searchHistoryStore.load()
        )
    )
    val uiState: StateFlow<VfsPickerUiState> = _uiState.asStateFlow()

    private val scrollPositions = LinkedHashMap<VfsUri, ScrollPosition>(64, 0.75f, true)
    private var refreshJob: Job? = null
    private var searchJob: Job? = null
    private var refreshToken = 0L

    init {
        loadStorageRoots()
        refresh(showSpinner = false)
    }

    fun submitArchivePassword(password: String) = ArchivePasswordManager.submitPassword(password)
    fun cancelArchivePassword() = ArchivePasswordManager.cancelPrompt()
    fun submitSshAuthChallenge(answers: Array<String>) = SshAuthInteractionManager.submitChallenge(answers)
    fun submitSshHostKeyDecision(trust: Boolean) = SshAuthInteractionManager.submitHostKeyDecision(trust)
    fun cancelSshAuth() = SshAuthInteractionManager.cancelCurrent()

    fun loadStorageRoots() {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val internalUri = VfsUri.local(Environment.getExternalStorageDirectory().absolutePath)
            val rootUri = VfsUri.local("/")
            val isPrivileged = container.backendManager.currentMode != BackendMode.NO_ROOT
            val detected = ExternalStorageMonitor(app).scan(isPrivileged)
            val mounted = container.mountedStorageStore.load()
            val remotes = container.remoteStorageStore.load()

            val roots = buildList {
                add(
                    DirectoryPickerRoot(
                        id = "internal",
                        label = app.getString(R.string.bookmark_internal_storage),
                        subtitle = internalUri.displayPath(),
                        uri = internalUri,
                        icon = Icons.Default.Folder
                    )
                )
                add(
                    DirectoryPickerRoot(
                        id = "root",
                        label = app.getString(R.string.bookmark_root),
                        subtitle = rootUri.displayPath(),
                        uri = rootUri,
                        icon = Icons.Default.Folder
                    )
                )
                detected.forEach { storage ->
                    val boundSaf = mounted.firstOrNull {
                        ExternalStorageMonitor.isSafMountForVolumeRoot(storage, it)
                    }
                    val target = when {
                        storage.canAccessDirectly -> storage.vfsUri
                        boundSaf != null -> boundSaf.rootVfsUri
                        else -> null
                    }
                    if (target != null) {
                        add(
                            DirectoryPickerRoot(
                                id = "detected:${storage.id}",
                                label = storage.label,
                                subtitle = storage.path,
                                uri = target,
                                icon = if (storage.kind == ExternalStorageKind.USB) {
                                    Icons.Default.Usb
                                } else {
                                    Icons.Default.SdStorage
                                }
                            )
                        )
                    }
                }
                mounted.filterNot { mount ->
                    detected.any { ExternalStorageMonitor.isSafMountForVolumeRoot(it, mount) }
                }.forEach { mount ->
                    add(
                        DirectoryPickerRoot(
                            id = "saf:${mount.treeUri}",
                            label = mount.label,
                            subtitle = mount.rootVfsUri.displayPath(),
                            uri = mount.rootVfsUri,
                            icon = Icons.Default.SdStorage
                        )
                    )
                }
                remotes.forEach { remote ->
                    add(
                        DirectoryPickerRoot(
                            id = "remote:${remote.id}",
                            label = remote.displayName,
                            subtitle = remote.subtitle,
                            uri = remote.rootVfsUri,
                            icon = container.remoteProtocolRegistry
                                .findById(remote.protocolId)?.icon
                                ?: Icons.Default.CloudQueue
                        )
                    )
                }
            }
            _uiState.update { it.copy(storageRoots = roots) }
        }
    }

    fun navigate(
        uri: VfsUri,
        recordHistory: Boolean = true,
        highlightUri: VfsUri? = null,
        restoreScroll: Boolean = false
    ) {
        val highlights = setOfNotNull(highlightUri)
        val current = _uiState.value.pane.uri
        if (current == uri) {
            refresh(showSpinner = false, highlightUris = highlights)
            return
        }
        _uiState.update { state ->
            val pane = state.pane
            val nextBack = if (recordHistory) (pane.backStack + current).takeLast(50) else pane.backStack
            val targetScroll = if (restoreScroll && highlightUri == null) {
                scrollPositions[uri] ?: ScrollPosition()
            } else {
                ScrollPosition()
            }
            state.copy(
                isMultiSelectMode = false,
                isFilterVisible = false,
                filterQuery = "",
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
            )
        }
        refresh(showSpinner = false, isNavigation = true, highlightUris = highlights)
    }

    fun canNavigateBack(): Boolean {
        val pane = _uiState.value.pane
        return pane.canGoBack || vfsManager.parentOf(pane.uri) != null
    }


    fun navigateBack() {
        val pane = _uiState.value.pane
        val prev = pane.backStack.lastOrNull() ?: return
        val targetScroll = scrollPositions[prev] ?: ScrollPosition()
        _uiState.update { state ->
            state.copy(
                isMultiSelectMode = false,
                isFilterVisible = false,
                filterQuery = "",
                pane = state.pane.copy(
                    uri = prev,
                    backStack = state.pane.backStack.dropLast(1),
                    forwardStack = (state.pane.forwardStack + state.pane.uri).takeLast(50),
                    isLoading = true,
                    isNavigating = true,
                    selectedUris = emptySet(),
                    highlightRequest = null,
                    initialScroll = targetScroll,
                    error = null
                )
            )
        }
        refresh(showSpinner = false, isNavigation = true)
    }


    fun canNavigateUp(): Boolean {
        return vfsManager.parentOf(_uiState.value.pane.uri) != null
    }

    fun canHandleSystemBack(): Boolean {
        return when (backButtonBehavior) {
            BackButtonBehavior.HISTORY_STACK -> _uiState.value.pane.canGoBack
            BackButtonBehavior.PARENT_DIRECTORY -> canNavigateUp()
        }
    }

    fun handleSystemBack() {
        when (backButtonBehavior) {
            BackButtonBehavior.HISTORY_STACK -> navigateBack()
            BackButtonBehavior.PARENT_DIRECTORY -> {
                val pane = _uiState.value.pane
                val parent = vfsManager.parentOf(pane.uri) ?: return
                if (pane.backStack.lastOrNull() == parent) {
                    navigateBack()
                } else {
                    navigate(parent, recordHistory = true, restoreScroll = true)
                }
            }
        }
    }


    fun navigateForward() {
        val pane = _uiState.value.pane
        val next = pane.forwardStack.lastOrNull() ?: return
        val targetScroll = scrollPositions[next] ?: ScrollPosition()
        _uiState.update { state ->
            state.copy(
                isMultiSelectMode = false,
                isFilterVisible = false,
                filterQuery = "",
                pane = state.pane.copy(
                    uri = next,
                    backStack = (state.pane.backStack + state.pane.uri).takeLast(50),
                    forwardStack = state.pane.forwardStack.dropLast(1),
                    isLoading = true,
                    isNavigating = true,
                    selectedUris = emptySet(),
                    highlightRequest = null,
                    initialScroll = targetScroll,
                    error = null
                )
            )
        }
        refresh(showSpinner = false, isNavigation = true)
    }

    fun navigateUp() {
        val parent = vfsManager.parentOf(_uiState.value.pane.uri) ?: return
        navigate(parent, recordHistory = true, restoreScroll = true)
    }

    fun refresh(
        showSpinner: Boolean = true,
        isNavigation: Boolean = false,
        highlightUris: Set<VfsUri> = emptySet()
    ) {
        val targetUri = _uiState.value.pane.uri
        val token = ++refreshToken
        refreshJob?.cancel()

        _uiState.update { state ->
            state.copy(
                pane = state.pane.copy(
                    isRefreshing = showSpinner || state.pane.isRefreshing,
                    isLoading = true,
                    isNavigating = isNavigation || state.pane.isNavigating
                )
            )
        }

        refreshJob = viewModelScope.launch {
            runCatching {
                val raw = vfsManager.list(targetUri)
                val filtered = if (_uiState.value.showHidden) raw else raw.filterNot { it.name.startsWith(".") }
                val sorted = sortEntries(filtered, _uiState.value.sortMode)
                val parentUri = vfsManager.parentOf(targetUri)
                if (parentUri != null) {
                    listOf(VfsNode(parentUri, "..", isDirectory = true, isParentEntry = true)) + sorted
                } else {
                    sorted
                }
            }.onSuccess { entries ->
                if (refreshToken != token) return@onSuccess
                _uiState.update { state ->
                    if (state.pane.uri != targetUri) return@update state
                    val validUris = entries.map { it.uri }.toSet()
                    val retained = state.pane.selectedUris.intersect(validUris)
                    val matchedHighlights = highlightUris.intersect(validUris)
                    state.copy(
                        isMultiSelectMode = state.isMultiSelectMode && retained.isNotEmpty(),
                        pane = state.pane.copy(
                            entriesUri = targetUri,
                            entries = entries,
                            isRefreshing = false,
                            isLoading = false,
                            isNavigating = false,
                            selectedUris = retained,
                            highlightRequest = if (matchedHighlights.isNotEmpty()) {
                                HighlightRequest(matchedHighlights)
                            } else {
                                state.pane.highlightRequest
                            },
                            error = null
                        )
                    )
                }
            }.onFailure { err ->
                if (err is ArchivePasswordCancelledException || err is SshAuthCancelledException) {
                    if (refreshToken != token) return@onFailure
                    val prev = _uiState.value.pane.backStack.lastOrNull()
                    if (isNavigation && prev != null) {
                        navigateBack()
                    } else {
                        _uiState.update {
                            it.copy(pane = it.pane.copy(isRefreshing = false, isLoading = false, isNavigating = false))
                        }
                    }
                    return@onFailure
                }
                if (err is CancellationException) throw err
                if (refreshToken != token) return@onFailure
                val parentUri = vfsManager.parentOf(targetUri)
                val fallback = if (parentUri != null) {
                    listOf(VfsNode(parentUri, "..", isDirectory = true, isParentEntry = true))
                } else {
                    emptyList()
                }
                _uiState.update { state ->
                    state.copy(
                        isMultiSelectMode = false,
                        pane = state.pane.copy(
                            entriesUri = targetUri,
                            entries = fallback,
                            isRefreshing = false,
                            isLoading = false,
                            isNavigating = false,
                            selectedUris = emptySet(),
                            error = err.message ?: "Error"
                        )
                    )
                }
            }
        }
    }

    fun clearSelection() {
        _uiState.update { state ->
            state.copy(
                isMultiSelectMode = false,
                pane = state.pane.copy(selectedUris = emptySet())
            )
        }
    }

    fun toggleSelection(uri: VfsUri) {
        _uiState.update { state ->
            val current = state.pane.selectedUris
            val next = if (uri in current) current - uri else current + uri
            state.copy(
                pane = state.pane.copy(selectedUris = next),
                isMultiSelectMode = next.isNotEmpty()
            )
        }
    }

    fun setSelection(selected: Set<VfsUri>, commitExitIfEmpty: Boolean) {
        val filesOnly = selected.filterNot { uri ->
            _uiState.value.pane.entries.firstOrNull { it.uri == uri }?.isDirectory == true
        }.toSet()
        _uiState.update { state ->
            state.copy(
                pane = state.pane.copy(selectedUris = filesOnly),
                isMultiSelectMode = if (commitExitIfEmpty && filesOnly.isEmpty()) false else state.isMultiSelectMode
            )
        }
    }

    fun clearHighlight() {
        _uiState.update { it.copy(pane = it.pane.copy(highlightRequest = null)) }
    }

    fun toggleFilter() {
        _uiState.update {
            val nextVisible = !it.isFilterVisible
            it.copy(
                isFilterVisible = nextVisible,
                filterQuery = if (nextVisible) it.filterQuery else ""
            )
        }
    }

    fun updateFilterQuery(query: String) {
        _uiState.update { it.copy(filterQuery = query) }
    }

    fun setShowGoToPathDialog(show: Boolean) {
        _uiState.update { it.copy(showGoToPathDialog = show) }
    }

    fun goToPath(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        setShowGoToPathDialog(false)

        val currentUri = _uiState.value.pane.uri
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

        viewModelScope.launch {
            val node = runCatching { vfsManager.stat(targetUri) }.getOrNull()
            if (node == null) {
                val exists = runCatching { vfsManager.exists(targetUri) }.getOrDefault(false)
                if (!exists) {
                    _messages.tryEmit(getApplication<Application>().getString(R.string.msg_path_not_found))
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

    fun openSearch() {
        _uiState.update {
            it.copy(
                showSearch = true,
                searchHistory = searchHistoryStore.load()
            )
        }
    }

    fun closeSearch() {
        stopSearch()
        _uiState.update { it.copy(showSearch = false) }
    }

    fun startSearch(request: SearchRequest) {
        stopSearch()
        val recordedQuery = request.nameQuery.ifBlank { request.contentQuery }
        val updatedHistory = searchHistoryStore.record(recordedQuery)
        _uiState.update {
            it.copy(
                searchHistory = updatedHistory,
                searchProgress = SearchProgressState(isRunning = true)
            )
        }
        searchJob = viewModelScope.launch {
            runCatching {
                searchEngine.search(request).collect { progress ->
                    _uiState.update { it.copy(searchProgress = progress) }
                }
            }.onFailure { err ->
                val msg = if (err is PatternSyntaxException) {
                    getApplication<Application>().getString(R.string.search_invalid_regex)
                } else {
                    err.message ?: "Error"
                }
                _uiState.update {
                    it.copy(searchProgress = it.searchProgress.copy(isRunning = false, error = msg))
                }
            }
        }
    }

    fun stopSearch() {
        searchJob?.cancel()
        searchJob = null
        _uiState.update {
            it.copy(searchProgress = it.searchProgress.copy(isRunning = false))
        }
    }

    fun removeSearchHistoryItem(query: String) {
        val updated = searchHistoryStore.remove(query)
        _uiState.update { it.copy(searchHistory = updated) }
    }

    fun clearSearchHistory() {
        searchHistoryStore.clear()
        _uiState.update { it.copy(searchHistory = emptyList()) }
    }

    fun cancelLoading() {
        val pane = _uiState.value.pane
        if (!pane.isLoading && !pane.isNavigating && !pane.isRefreshing) return

        refreshJob?.cancel()
        refreshJob = null
        refreshToken++

        _uiState.update { state ->
            val current = state.pane
            val shouldRevertUri = current.isNavigating && current.uri != current.entriesUri
            val nextBackStack =
                if (shouldRevertUri && current.backStack.lastOrNull() == current.entriesUri) {
                    current.backStack.dropLast(1)
                } else {
                    current.backStack
                }
            state.copy(
                pane = current.copy(
                    uri = if (shouldRevertUri) current.entriesUri else current.uri,
                    backStack = nextBackStack,
                    isLoading = false,
                    isNavigating = false,
                    isRefreshing = false
                )
            )
        }
    }

    fun locateSearchHit(hit: SearchHit) {
        stopSearch()
        val targetDir = vfsManager.parentOf(hit.node.uri) ?: hit.node.uri
        _uiState.update {
            it.copy(
                showSearch = false,
                isFilterVisible = false,
                filterQuery = ""
            )
        }
        navigate(targetDir, recordHistory = true, highlightUri = hit.node.uri)
    }

    fun toggleShowHidden() {
        _uiState.update { it.copy(showHidden = !it.showHidden) }
        refresh(showSpinner = false)
    }

    fun setShowSortDialog(show: Boolean) {
        _uiState.update { it.copy(showSortDialog = show) }
    }

    fun setSortMode(mode: SortMode) {
        _uiState.update { it.copy(sortMode = mode, showSortDialog = false) }
        refresh(showSpinner = false)
    }

    fun saveScrollPosition(uri: VfsUri, index: Int, offset: Int) {
        scrollPositions[uri] = ScrollPosition(index, offset)
    }

    private fun sortEntries(entries: List<VfsNode>, mode: SortMode): List<VfsNode> {
        val comparator = when (mode) {
            SortMode.NAME_ASC -> compareBy<VfsNode> { !it.isDirectory }.thenBy { it.name.lowercase() }
            SortMode.NAME_DESC -> compareBy<VfsNode> { !it.isDirectory }.thenByDescending { it.name.lowercase() }
            SortMode.SIZE_DESC -> compareBy<VfsNode> { !it.isDirectory }.thenByDescending { it.size }
            SortMode.DATE_DESC -> compareBy<VfsNode> { !it.isDirectory }.thenByDescending { it.lastModified }
        }
        return entries.sortedWith(comparator)
    }

    override fun onCleared() {
        thumbnailLoader.clear()
        refreshJob?.cancel()
        searchJob?.cancel()
    }
}