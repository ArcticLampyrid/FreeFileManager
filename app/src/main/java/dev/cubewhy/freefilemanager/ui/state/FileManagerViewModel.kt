package dev.cubewhy.freefilemanager.ui.state

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cubewhy.freefilemanager.FreeFileManagerApp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.archive.ArchiveBackend
import dev.cubewhy.freefilemanager.archive.ArchivePasswordCancelledException
import dev.cubewhy.freefilemanager.archive.ArchivePasswordManager
import dev.cubewhy.freefilemanager.archive.ArchiveUtils
import dev.cubewhy.freefilemanager.archive.CompressionAlgorithm
import dev.cubewhy.freefilemanager.archive.CompressionRequest
import dev.cubewhy.freefilemanager.archive.ExternalArchiveResolver
import dev.cubewhy.freefilemanager.archive.OperationProgress
import dev.cubewhy.freefilemanager.backend.BackendMode
import dev.cubewhy.freefilemanager.editor.EditorSessionStore
import dev.cubewhy.freefilemanager.editor.TextEditorOpener
import dev.cubewhy.freefilemanager.editor.TextEditorSession
import dev.cubewhy.freefilemanager.hex.HexViewerOpener
import dev.cubewhy.freefilemanager.search.SearchHistoryStore
import dev.cubewhy.freefilemanager.search.SearchHit
import dev.cubewhy.freefilemanager.search.SearchProgressState
import dev.cubewhy.freefilemanager.search.SearchRequest
import dev.cubewhy.freefilemanager.search.VfsSearchEngine
import dev.cubewhy.freefilemanager.server.FileServerManager
import dev.cubewhy.freefilemanager.server.FileServerService
import dev.cubewhy.freefilemanager.task.ActiveTaskState
import dev.cubewhy.freefilemanager.task.ConflictSession
import dev.cubewhy.freefilemanager.task.FileTaskManager
import dev.cubewhy.freefilemanager.ui.components.QuickSheetTab
import dev.cubewhy.freefilemanager.util.ChecksumAlgorithm
import dev.cubewhy.freefilemanager.util.ChecksumCalculator
import dev.cubewhy.freefilemanager.util.ChecksumResult
import dev.cubewhy.freefilemanager.util.GitHubRelease
import dev.cubewhy.freefilemanager.util.SharedUriPathResolver
import dev.cubewhy.freefilemanager.util.SystemFileActions
import dev.cubewhy.freefilemanager.util.UpdateCheckResult
import dev.cubewhy.freefilemanager.util.UpdateChecker
import dev.cubewhy.freefilemanager.util.UriLocateResult
import dev.cubewhy.freefilemanager.vfs.ArchiveVfsProvider
import dev.cubewhy.freefilemanager.vfs.Bookmark
import dev.cubewhy.freefilemanager.vfs.CreatePathCheck
import dev.cubewhy.freefilemanager.vfs.DetectedExternalStorage
import dev.cubewhy.freefilemanager.vfs.DiskUsage
import dev.cubewhy.freefilemanager.vfs.ExternalStorageMonitor
import dev.cubewhy.freefilemanager.vfs.LocalVfsProvider
import dev.cubewhy.freefilemanager.vfs.MountedStorage
import dev.cubewhy.freefilemanager.vfs.SafVfsProvider
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.vfs.remote.KnownSshHost
import dev.cubewhy.freefilemanager.vfs.remote.RemoteStorageConfig
import dev.cubewhy.freefilemanager.vfs.remote.RemoteVfsProvider
import dev.cubewhy.freefilemanager.vfs.remote.SshAuthCancelledException
import dev.cubewhy.freefilemanager.vfs.remote.protocols.SshAuthInteractionManager
import dev.cubewhy.freefilemanager.viewer.ApkViewerOpener
import dev.cubewhy.freefilemanager.viewer.ArchiveOpener
import dev.cubewhy.freefilemanager.viewer.AudioPlayerOpener
import dev.cubewhy.freefilemanager.viewer.FileOpener
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ImageViewerOpener
import dev.cubewhy.freefilemanager.viewer.NavigationOpener
import dev.cubewhy.freefilemanager.viewer.TextEditorFileOpener
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import dev.cubewhy.freefilemanager.viewer.VideoPlayerOpener
import dev.cubewhy.freefilemanager.viewer.ViewerOpener
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class PaneSide {
    LEFT, RIGHT;

    fun opposite(): PaneSide = if (this == LEFT) RIGHT else LEFT
}

enum class SortMode {
    NAME_ASC, NAME_DESC, SIZE_DESC, DATE_DESC
}

data class HighlightRequest(
    val uris: Set<VfsUri>,
    val token: Long = System.nanoTime()
)

data class ScrollPosition(
    val index: Int = 0,
    val offset: Int = 0
)

data class PaneState(
    val instanceId: Int,
    val uri: VfsUri,
    val entriesUri: VfsUri = uri,
    val entries: List<VfsNode> = emptyList(),
    val backStack: List<VfsUri> = emptyList(),
    val forwardStack: List<VfsUri> = emptyList(),
    val folderCount: Int = 0,
    val fileCount: Int = 0,
    val diskUsage: DiskUsage? = null,
    val isRefreshing: Boolean = false,
    val isLoading: Boolean = false,
    val isNavigating: Boolean = false,
    val selectedUris: Set<VfsUri> = emptySet(),
    val highlightRequest: HighlightRequest? = null,
    val initialScroll: ScrollPosition = ScrollPosition(),
    val error: String? = null
) {
    val canGoBack: Boolean get() = backStack.isNotEmpty()
    val canGoForward: Boolean get() = forwardStack.isNotEmpty()
}

data class ActiveViewer(
    val node: VfsNode,
    val opener: ViewerOpener,
    val siblings: List<VfsNode> = emptyList()
)

data class ContextSheetTarget(
    val pane: PaneSide,
    val node: VfsNode
)

sealed interface ExternalStorageEntry {
    val orderKey: String

    data class Detected(val storage: DetectedExternalStorage) : ExternalStorageEntry {
        override val orderKey: String get() = "detected:${storage.id}"
    }

    data class ManualSaf(val storage: MountedStorage) : ExternalStorageEntry {
        override val orderKey: String get() = "saf:${storage.treeUri}"
    }
}

sealed interface FileDialogState {
    data object None : FileDialogState
    data class Create(val pane: PaneSide) : FileDialogState
    data class DeleteConfirm(val pane: PaneSide, val targets: List<VfsNode>) : FileDialogState
    data class OpenWith(val pane: PaneSide, val node: VfsNode) : FileDialogState
    data class Compress(val pane: PaneSide, val targets: List<VfsNode>) : FileDialogState
    data object Sort : FileDialogState
    data class Chmod(val node: VfsNode) : FileDialogState
    data class GoToPath(val pane: PaneSide, val initialPath: String) : FileDialogState
    data class Rename(val pane: PaneSide, val node: VfsNode) : FileDialogState
    data class CreateSymlink(
        val pane: PaneSide,
        val initialTargetPath: String = "",
        val initialLinkName: String = ""
    ) : FileDialogState

    data class RemoteStorageEditor(val editing: RemoteStorageConfig? = null) : FileDialogState
    data class Checksum(val node: VfsNode) : FileDialogState
    data class ExtractArchive(
        val pane: PaneSide,
        val archiveRootUri: VfsUri,
        val initialDestUri: VfsUri
    ) : FileDialogState
}

data class PendingAppUpdate(
    val currentVersion: String,
    val release: GitHubRelease
)

enum class BackButtonBehavior {
    HISTORY_STACK,
    PARENT_DIRECTORY
}

data class FileManagerUiState(
    val activePane: PaneSide = PaneSide.LEFT,
    val leftPane: PaneState,
    val rightPane: PaneState,
    val leftHomeUri: VfsUri,
    val rightHomeUri: VfsUri,
    val sortMode: SortMode = SortMode.NAME_ASC,
    val showHidden: Boolean = false,
    val isMultiSelectMode: Boolean = false,
    val isFilterVisible: Boolean = false,
    val filterQuery: String = "",
    val backendMode: BackendMode = BackendMode.NO_ROOT,
    val backendAvailability: Map<BackendMode, Boolean> = emptyMap(),
    val bookmarks: List<Bookmark> = emptyList(),
    val backButtonBehavior: BackButtonBehavior = BackButtonBehavior.HISTORY_STACK,
    val contextSheet: ContextSheetTarget? = null,
    val dialog: FileDialogState = FileDialogState.None,
    val activeViewer: ActiveViewer? = null,
    val showSettings: Boolean = false,
    val showSearch: Boolean = false,
    val searchHistory: List<String> = emptyList(),
    val searchProgress: SearchProgressState = SearchProgressState(),
    val mountedStorages: List<MountedStorage> = emptyList(),
    val partitionUsages: Map<VfsUri, DiskUsage> = emptyMap(),
    val navigationHistory: List<VfsUri> = emptyList(),
    val showQuickSheet: Boolean = false,
    val quickSheetInitialTab: QuickSheetTab = QuickSheetTab.HISTORY,
    val quickSheetPreselectedBookmark: VfsUri? = null,
    val lastQuickSheetTab: QuickSheetTab = QuickSheetTab.HISTORY,
    val detectedExternalStorages: List<DetectedExternalStorage> = emptyList(),
    val externalStorageOrder: List<String> = emptyList(),
    val remoteStorages: List<RemoteStorageConfig> = emptyList(),
    val calculateChecksumRemotely: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val isCheckingUpdate: Boolean = false,
    val pendingUpdate: PendingAppUpdate? = null,
    val showServer: Boolean = false,
    val customSuPath: String = "",
    val autoBackupOnSave: Boolean = false,
    val autoBackupOnRemote: Boolean = false,
    val remoteSearchEnabled: Boolean = true,
    val multithreadedCompression: Boolean = true,
    val maxCompressionThreads: Int = ArchiveUtils.maxWorkerCount(),
    val compressionThreads: Int = ArchiveUtils.defaultWorkerCount()
) {
    val orderedExternalStorages: List<ExternalStorageEntry>
        get() {
            val manualOnlySafMounts = mountedStorages.filterNot { mount ->
                detectedExternalStorages.any { detected ->
                    ExternalStorageMonitor.isSafMountForVolumeRoot(detected, mount)
                }
            }
            val entries: List<ExternalStorageEntry> =
                detectedExternalStorages.map { ExternalStorageEntry.Detected(it) } +
                        manualOnlySafMounts.map { ExternalStorageEntry.ManualSaf(it) }
            if (externalStorageOrder.isEmpty()) return entries
            val rankMap = externalStorageOrder.withIndex().associate { it.value to it.index }
            return entries.withIndex()
                .sortedWith(
                    compareBy<IndexedValue<ExternalStorageEntry>> {
                        rankMap[it.value.orderKey] ?: Int.MAX_VALUE
                    }.thenBy { it.index }
                )
                .map { it.value }
        }

    fun paneState(side: PaneSide): PaneState = if (side == PaneSide.LEFT) leftPane else rightPane
    val activePaneState: PaneState get() = paneState(activePane)

    fun homeUri(side: PaneSide): VfsUri = if (side == PaneSide.LEFT) leftHomeUri else rightHomeUri
    val activeHomeUri: VfsUri get() = homeUri(activePane)

    fun displayedPaneState(side: PaneSide): PaneState {
        val raw = paneState(side)
        if (!isFilterVisible || filterQuery.isBlank() || side != activePane) return raw
        val q = filterQuery.trim()
        return raw.copy(
            entries = raw.entries.filter {
                it.isParentEntry || it.name.contains(q, ignoreCase = true)
            }
        )
    }
}

class FileManagerViewModel(application: Application) : AndroidViewModel(application) {
    private val container = FreeFileManagerApp.container(application)
    val backendManager = container.backendManager
    val vfsManager = container.vfsManager
    val archiveRegistry = container.archiveRegistry
    val remoteProtocolRegistry = container.remoteProtocolRegistry
    private val remoteStorageStore = container.remoteStorageStore
    private val sshKnownHostsStore = container.sshKnownHostsStore
    val sshKnownHosts: StateFlow<List<KnownSshHost>> = sshKnownHostsStore.hosts
    private val remoteVfsProvider = container.remoteVfsProvider
    private val mountedStorageStore = container.mountedStorageStore
    val fileOpenerRegistry = FileOpenerRegistry()
    val textEditorSession = TextEditorSession(
        vfsManager = vfsManager,
        scope = viewModelScope,
        onMessage = { emitMessage(it) },
        onFilesChanged = { refreshAll(showSpinner = false) },
        store = EditorSessionStore(application)
    )
    private val externalStorageMonitor = ExternalStorageMonitor(application)

    val thumbnailLoader = ThumbnailLoader(
        context = application,
        vfsManager = vfsManager,
        openerRegistry = fileOpenerRegistry
    )

    private val bookmarkPrefs =
        application.getSharedPreferences("ffm_bookmarks", Context.MODE_PRIVATE)

    val taskState: StateFlow<ActiveTaskState?> = FileTaskManager.taskState

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _uiState: MutableStateFlow<FileManagerUiState>
    val uiState: StateFlow<FileManagerUiState>

    private val searchEngine = VfsSearchEngine(vfsManager)
    private val searchHistoryStore = SearchHistoryStore(application)
    private val settingsPrefs =
        application.getSharedPreferences("ffm_settings", Context.MODE_PRIVATE)
    private var searchJob: kotlinx.coroutines.Job? = null

    private val refreshJobs = mutableMapOf<PaneSide, kotlinx.coroutines.Job>()
    private val refreshTokens = mutableMapOf(PaneSide.LEFT to 0L, PaneSide.RIGHT to 0L)

    init {
        val autoBackupOnSave = settingsPrefs.getBoolean(KEY_AUTO_BACKUP_ON_SAVE, false)
        val autoBackupOnRemote = settingsPrefs.getBoolean(KEY_AUTO_BACKUP_ON_REMOTE, false)
        vfsManager.autoBackupPolicy = dev.cubewhy.freefilemanager.vfs.AutoBackupPolicy(
            enabled = autoBackupOnSave,
            includeRemote = autoBackupOnRemote
        )

        vfsManager.register(LocalVfsProvider(backendManager))
        vfsManager.register(ArchiveVfsProvider(vfsManager, archiveRegistry, application.cacheDir))
        vfsManager.register(SafVfsProvider(application))
        vfsManager.register(remoteVfsProvider)

        FileServerManager.attachVfs(vfsManager)

        fileOpenerRegistry.register(TextEditorOpener)
        fileOpenerRegistry.register(HexViewerOpener)
        fileOpenerRegistry.register(ImageViewerOpener)
        fileOpenerRegistry.register(AudioPlayerOpener)
        fileOpenerRegistry.register(VideoPlayerOpener)
        fileOpenerRegistry.register(ArchiveOpener(archiveRegistry))
        fileOpenerRegistry.register(
            ApkViewerOpener(
                backendManager = backendManager,
                isRootAvailable = { _uiState.value.backendAvailability[BackendMode.ROOT] == true },
                isShizukuAvailable = { _uiState.value.backendAvailability[BackendMode.SHIZUKU] == true },
                onOpenAsArchive = { apkNode ->
                    closeViewer()
                    if (_uiState.value.showSearch) {
                        closeSearch()
                    }
                    navigate(_uiState.value.activePane, VfsUri.archive(apkNode.uri))
                }
            )
        )

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            ExternalArchiveResolver.cleanupStaleCache(application.cacheDir)
            SharedUriPathResolver.cleanupTempDir(application.cacheDir)
        }

        val storageRoot = Environment.getExternalStorageDirectory().absolutePath
        val downloadDir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        ).absolutePath
        val savedLeftHome = loadHomeUri(PaneSide.LEFT, VfsUri.local(storageRoot))
        val savedRightHome = loadHomeUri(PaneSide.RIGHT, VfsUri.local(downloadDir))

        initDefaultBookmarks()

        val savedBackBehavior = settingsPrefs.getString(
            KEY_BACK_BUTTON_BEHAVIOR,
            BackButtonBehavior.HISTORY_STACK.name
        ).let { raw ->
            runCatching { BackButtonBehavior.valueOf(raw ?: "") }
                .getOrDefault(BackButtonBehavior.HISTORY_STACK)
        }

        val maxThreads = ArchiveUtils.maxWorkerCount()
        val savedThreads = settingsPrefs.getInt(KEY_COMPRESSION_THREADS, maxThreads)
            .coerceIn(if (maxThreads >= 2) 2 else 1, maxThreads)

        _uiState = MutableStateFlow(
            FileManagerUiState(
                leftPane = PaneState(uri = savedLeftHome, instanceId = 0),
                rightPane = PaneState(uri = savedRightHome, instanceId = 1),
                leftHomeUri = savedLeftHome,
                rightHomeUri = savedRightHome,
                backendMode = backendManager.currentMode,
                bookmarks = loadBookmarks(),
                backButtonBehavior = savedBackBehavior,
                mountedStorages = mountedStorageStore.load(),
                externalStorageOrder = loadExternalStorageOrder(),
                searchHistory = searchHistoryStore.load(),
                navigationHistory = loadNavigationHistory(),
                remoteStorages = remoteStorageStore.load(),
                calculateChecksumRemotely = settingsPrefs.getBoolean(KEY_REMOTE_CHECKSUM, true),
                autoCheckUpdates = settingsPrefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true),
                customSuPath = backendManager.customSuPath,
                autoBackupOnSave = autoBackupOnSave,
                autoBackupOnRemote = autoBackupOnRemote,
                remoteSearchEnabled = settingsPrefs.getBoolean(KEY_REMOTE_SEARCH, true),
                multithreadedCompression = settingsPrefs.getBoolean(KEY_MULTITHREADED_COMPRESSION, true),
                maxCompressionThreads = maxThreads,
                compressionThreads = savedThreads,
            )
        )
        uiState = _uiState.asStateFlow()

        externalStorageMonitor.startObserving {
            refreshExternalStorages(notifyChanges = true)
        }
        refreshExternalStorages(notifyChanges = false)

        pruneDeadExternalStorages()
        refreshBackendAvailability()
        refreshAll()

        refreshDrawerDiskUsages()

        if (_uiState.value.autoCheckUpdates) {
            checkForUpdates(manual = false)
        }
    }

    fun setMultithreadedCompression(enabled: Boolean) {
        settingsPrefs.edit { putBoolean(KEY_MULTITHREADED_COMPRESSION, enabled) }
        _uiState.update { it.copy(multithreadedCompression = enabled) }
    }

    fun setCompressionThreads(threads: Int) {
        val maxThreads = _uiState.value.maxCompressionThreads
        val minThreads = if (maxThreads >= 2) 2 else 1
        val clamped = threads.coerceIn(minThreads, maxThreads)
        settingsPrefs.edit { putInt(KEY_COMPRESSION_THREADS, clamped) }
        _uiState.update { it.copy(compressionThreads = clamped) }
    }

    fun setRemoteSearchEnabled(enabled: Boolean) {
        settingsPrefs.edit { putBoolean(KEY_REMOTE_SEARCH, enabled) }
        remoteVfsProvider.remoteSearchEnabled = enabled
        _uiState.update { it.copy(remoteSearchEnabled = enabled) }
    }

    fun cancelPaneLoading(side: PaneSide = _uiState.value.activePane) {
        val pane = _uiState.value.paneState(side)
        if (!pane.isLoading && !pane.isNavigating && !pane.isRefreshing) return

        refreshJobs[side]?.cancel()
        refreshJobs.remove(side)
        refreshTokens[side] = (refreshTokens[side] ?: 0L) + 1L

        updatePane(side) { current ->
            val shouldRevertUri = current.isNavigating && current.uri != current.entriesUri
            val nextBackStack = if (shouldRevertUri && current.backStack.lastOrNull() == current.entriesUri) {
                current.backStack.dropLast(1)
            } else {
                current.backStack
            }
            current.copy(
                uri = if (shouldRevertUri) current.entriesUri else current.uri,
                backStack = nextBackStack,
                isLoading = false,
                isNavigating = false,
                isRefreshing = false
            )
        }
    }

    fun openServerFromNotification() {
        textEditorSession.hideTemporarily()
        _uiState.update {
            it.copy(
                showServer = true,
                showSettings = false,
                showSearch = false,
                activeViewer = null,
                showQuickSheet = false,
                contextSheet = null,
                dialog = FileDialogState.None
            )
        }
    }

    fun setBackButtonBehavior(behavior: BackButtonBehavior) {
        settingsPrefs.edit { putString(KEY_BACK_BUTTON_BEHAVIOR, behavior.name) }
        _uiState.update { it.copy(backButtonBehavior = behavior) }
    }

    fun canHandleSystemBack(side: PaneSide = _uiState.value.activePane): Boolean {
        return when (_uiState.value.backButtonBehavior) {
            BackButtonBehavior.HISTORY_STACK -> _uiState.value.paneState(side).canGoBack
            BackButtonBehavior.PARENT_DIRECTORY -> canNavigateUp(side)
        }
    }

    fun handleSystemBack(side: PaneSide = _uiState.value.activePane) {
        when (_uiState.value.backButtonBehavior) {
            BackButtonBehavior.HISTORY_STACK -> navigateBack(side)
            BackButtonBehavior.PARENT_DIRECTORY -> {
                val pane = _uiState.value.paneState(side)
                val parent = vfsManager.parentOf(pane.uri) ?: return
                if (pane.backStack.lastOrNull() == parent) {
                    // Pop history stack directly and restore saved scroll position
                    navigateBack(side)
                } else {
                    // Navigate to parent while still restoring saved scroll position
                    navigate(side, parent, recordHistory = true, restoreScroll = true)
                }
            }
        }
    }

    fun setAutoBackupOnSave(enabled: Boolean) {
        settingsPrefs.edit { putBoolean(KEY_AUTO_BACKUP_ON_SAVE, enabled) }
        _uiState.update { it.copy(autoBackupOnSave = enabled) }
        vfsManager.autoBackupPolicy = vfsManager.autoBackupPolicy.copy(enabled = enabled)
    }

    fun setAutoBackupOnRemote(enabled: Boolean) {
        settingsPrefs.edit { putBoolean(KEY_AUTO_BACKUP_ON_REMOTE, enabled) }
        _uiState.update { it.copy(autoBackupOnRemote = enabled) }
        vfsManager.autoBackupPolicy = vfsManager.autoBackupPolicy.copy(includeRemote = enabled)
    }

    fun openServer() {
        _uiState.update { it.copy(showServer = true) }
    }

    fun closeServer() {
        _uiState.update { it.copy(showServer = false) }
    }

    fun setCustomSuPath(path: String) {
        val normalized = path.trim()
        backendManager.setCustomSuPath(normalized)
        _uiState.update { it.copy(customSuPath = normalized) }
        refreshBackendAvailability()
        if (_uiState.value.backendMode == BackendMode.ROOT) {
            refreshAll(showSpinner = false)
        }
    }

    fun setAutoCheckUpdates(enabled: Boolean) {
        settingsPrefs.edit { putBoolean(KEY_AUTO_CHECK_UPDATES, enabled) }
        _uiState.update { it.copy(autoCheckUpdates = enabled) }
    }

    fun checkForUpdates(manual: Boolean = true) {
        if (_uiState.value.isCheckingUpdate) return
        _uiState.update { it.copy(isCheckingUpdate = true) }

        viewModelScope.launch {
            val result = UpdateChecker.checkLatestRelease(getApplication())
            _uiState.update { it.copy(isCheckingUpdate = false) }

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val ignoredTag = settingsPrefs.getString(KEY_IGNORED_UPDATE_TAG, null)
                    if (manual || result.release.tagName != ignoredTag) {
                        _uiState.update {
                            it.copy(
                                pendingUpdate = PendingAppUpdate(
                                    currentVersion = result.currentVersion,
                                    release = result.release
                                )
                            )
                        }
                    }
                }

                is UpdateCheckResult.UpToDate -> {
                    if (manual) {
                        emitString(R.string.update_msg_up_to_date)
                    }
                }

                is UpdateCheckResult.Failed -> {
                    if (manual) {
                        val app = getApplication<Application>()
                        emitMessage(app.getString(R.string.update_msg_failed, result.message))
                    }
                }
            }
        }
    }

    fun dismissUpdateDialog() {
        _uiState.update { it.copy(pendingUpdate = null) }
    }

    fun ignoreUpdateVersion(tagName: String) {
        settingsPrefs.edit { putString(KEY_IGNORED_UPDATE_TAG, tagName) }
        _uiState.update { it.copy(pendingUpdate = null) }
    }

    fun reorderBookmarks(reordered: List<Bookmark>) {
        if (reordered == _uiState.value.bookmarks) return
        saveBookmarks(reordered)
        _uiState.update { it.copy(bookmarks = reordered) }
    }

    fun reorderRemoteStorages(reordered: List<RemoteStorageConfig>) {
        val orderedIds = reordered.map { it.id }
        if (orderedIds == _uiState.value.remoteStorages.map { it.id }) return
        _uiState.update { it.copy(remoteStorages = reordered) }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val persisted = remoteStorageStore.reorder(orderedIds)
            _uiState.update { it.copy(remoteStorages = persisted) }
        }
    }

    fun reorderExternalStorages(reordered: List<ExternalStorageEntry>) {
        val activeKeys = reordered.map { it.orderKey }
        val activeKeySet = activeKeys.toSet()
        val existingOrder = _uiState.value.externalStorageOrder
        val mergedOrder = buildList {
            var activeIdx = 0
            for (key in existingOrder) {
                if (key in activeKeySet) {
                    if (activeIdx < activeKeys.size) {
                        add(activeKeys[activeIdx++])
                    }
                } else if (key.startsWith("detected:")) {
                    add(key)
                }
            }
            while (activeIdx < activeKeys.size) {
                add(activeKeys[activeIdx++])
            }
        }.distinct()

        if (mergedOrder == existingOrder) return
        saveExternalStorageOrder(mergedOrder)

        val manualSafUris = reordered
            .filterIsInstance<ExternalStorageEntry.ManualSaf>()
            .map { it.storage.treeUri }
        val currentMounts = _uiState.value.mountedStorages
        val reorderedMounts = if (manualSafUris.isNotEmpty()) {
            val manualSet = manualSafUris.toSet()
            val byUri = currentMounts.associateBy { it.treeUri }
            buildList {
                var manualIdx = 0
                for (mount in currentMounts) {
                    if (mount.treeUri in manualSet) {
                        byUri[manualSafUris[manualIdx++]]?.let { add(it) }
                    } else {
                        add(mount)
                    }
                }
            }
        } else {
            currentMounts
        }

        _uiState.update {
            it.copy(
                externalStorageOrder = mergedOrder,
                mountedStorages = reorderedMounts
            )
        }

        if (manualSafUris.isNotEmpty()) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                mountedStorageStore.reorder(reorderedMounts.map { it.treeUri })
            }
        }
    }

    private fun loadExternalStorageOrder(): List<String> {
        val raw = settingsPrefs.getString(KEY_EXTERNAL_STORAGE_ORDER, null) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            List(arr.length()) { idx -> arr.getString(idx) }.filter { it.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    private fun saveExternalStorageOrder(keys: List<String>) {
        val arr = org.json.JSONArray()
        keys.forEach { arr.put(it) }
        settingsPrefs.edit { putString(KEY_EXTERNAL_STORAGE_ORDER, arr.toString()) }
    }

    fun setCalculateChecksumRemotely(enabled: Boolean) {
        settingsPrefs.edit { putBoolean(KEY_REMOTE_CHECKSUM, enabled) }
        _uiState.update { it.copy(calculateChecksumRemotely = enabled) }
    }

    suspend fun calculateChecksum(
        node: VfsNode,
        algorithm: ChecksumAlgorithm,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit
    ): ChecksumResult {
        return ChecksumCalculator.calculate(
            vfsManager = vfsManager,
            node = node,
            algorithm = algorithm,
            preferRemote = _uiState.value.calculateChecksumRemotely,
            onProgress = onProgress
        )
    }

    fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return

        when (intent.action) {
            FileServerService.ACTION_OPEN_SERVER -> {
                intent.action = null
                openServerFromNotification()
            }

            Intent.ACTION_SEND,
            Intent.ACTION_SEND_MULTIPLE -> {
                val sharedUri = extractSharedUri(intent)
                intent.action = null
                intent.removeExtra(Intent.EXTRA_STREAM)
                intent.clipData = null
                if (sharedUri != null) {
                    locateSharedUri(sharedUri)
                }
            }

            Intent.ACTION_VIEW -> {
                handleViewIntent(intent)
            }
        }
    }

    private fun extractSharedUri(intent: Intent): android.net.Uri? {
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                } ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                list?.firstOrNull()
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            }

            else -> null
        }
    }

    fun handleViewIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_VIEW) return
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val dataUri = intent.data ?: return
        val componentClass = intent.component?.className.orEmpty()

        when {
            componentClass.endsWith(".LocateInFfmAlias") -> {
                locateSharedUri(dataUri)
                return
            }

            componentClass.endsWith(".TextViewerAlias") -> {
                openExternalFileWith(dataUri, TextEditorOpener)
                return
            }

            componentClass.endsWith(".ImageViewerAlias") -> {
                openExternalFileWith(dataUri, ImageViewerOpener)
                return
            }

            componentClass.endsWith(".AudioPlayerAlias") -> {
                openExternalFileWith(dataUri, AudioPlayerOpener)
                return
            }

            componentClass.endsWith(".VideoPlayerAlias") -> {
                openExternalFileWith(dataUri, VideoPlayerOpener)
                return
            }
        }

        val mimeHint = intent.type
        val targetSide = PaneSide.RIGHT
        refreshJobs[targetSide]?.cancel()
        refreshTokens[targetSide] = (refreshTokens[targetSide] ?: 0L) + 1L

        textEditorSession.hideTemporarily()
        _uiState.update {
            it.copy(
                activePane = targetSide,
                showSettings = false,
                showSearch = false,
                activeViewer = null,
                showQuickSheet = false,
                contextSheet = null,
                dialog = FileDialogState.None,
                isMultiSelectMode = false
            )
        }
        updatePane(targetSide) {
            it.copy(isLoading = true, isNavigating = true, error = null)
        }

        viewModelScope.launch {
            runCatching {
                ExternalArchiveResolver.resolveToHostUri(
                    context = getApplication(),
                    uri = dataUri,
                    mimeTypeHint = mimeHint,
                    archiveRegistry = archiveRegistry
                )
            }.onSuccess { hostUri ->
                if (hostUri == null) {
                    updatePane(targetSide) {
                        it.copy(isLoading = false, isNavigating = false)
                    }
                    if (_uiState.value.paneState(targetSide).entries.isEmpty()) {
                        refreshPane(targetSide, showSpinner = false)
                    }
                    emitString(R.string.msg_unsupported_archive)
                    return@onSuccess
                }
                navigate(targetSide, VfsUri.archive(hostUri), recordHistory = true)
            }.onFailure { err ->
                updatePane(targetSide) {
                    it.copy(isLoading = false, isNavigating = false)
                }
                if (_uiState.value.paneState(targetSide).entries.isEmpty()) {
                    refreshPane(targetSide, showSpinner = false)
                }
                emitMessage(
                    err.message
                        ?: getApplication<Application>().getString(R.string.msg_external_archive_failed)
                )
            }
        }
    }

    private fun openExternalFileWith(uri: android.net.Uri, opener: FileOpener) {
        if (opener !is TextEditorFileOpener) {
            textEditorSession.hideTemporarily()
        }
        _uiState.update {
            it.copy(
                showSettings = false,
                showSearch = false,
                activeViewer = null,
                showQuickSheet = false,
                contextSheet = null,
                dialog = FileDialogState.None,
                isMultiSelectMode = false
            )
        }

        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = SharedUriPathResolver.resolve(
                context = app,
                uri = uri,
                existsCheck = { path ->
                    runCatching { vfsManager.exists(VfsUri.local(path)) }.getOrDefault(false)
                }
            )

            val resolvedUri: VfsUri? = when (result) {
                is UriLocateResult.Located -> VfsUri.local(result.path)
                is UriLocateResult.AccessDenied,
                is UriLocateResult.VirtualStream,
                is UriLocateResult.Unresolvable -> {
                    val preferredName = when (result) {
                        is UriLocateResult.AccessDenied ->
                            result.displayName ?: java.io.File(result.path).name

                        is UriLocateResult.VirtualStream -> result.displayName
                        is UriLocateResult.Unresolvable -> result.displayName
                    }
                    runCatching {
                        val tempFile = SharedUriPathResolver.copyToTemp(
                            context = app,
                            uri = uri,
                            preferredName = preferredName
                        )
                        VfsUri.local(tempFile.absolutePath)
                    }.getOrNull()
                }
            }

            if (resolvedUri == null) {
                emitString(R.string.msg_external_file_open_failed)
                return@launch
            }

            val localFile = java.io.File(resolvedUri.path)
            val node = runCatching { vfsManager.stat(resolvedUri) }.getOrNull() ?: VfsNode(
                uri = resolvedUri,
                name = localFile.name.ifEmpty { "file" },
                isDirectory = false,
                size = localFile.length(),
                lastModified = localFile.lastModified()
            )

            openWithOpener(_uiState.value.activePane, node, opener)
        }
    }

    fun refreshDrawerDiskUsages() {
        val storageRoot = VfsUri.local(Environment.getExternalStorageDirectory().absolutePath)
        val rootFs = VfsUri.local("/")
        val detectedUris = _uiState.value.detectedExternalStorages.map { it.vfsUri }
        val mountUris = _uiState.value.mountedStorages.map { it.rootVfsUri }
        val targets = (listOf(storageRoot, rootFs) + detectedUris + mountUris).distinct()

        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val usages = linkedMapOf<VfsUri, DiskUsage>()
            for (uri in targets) {
                runCatching { vfsManager.diskUsage(uri) }.getOrNull()?.let { usages[uri] = it }
            }
            _uiState.update { it.copy(partitionUsages = usages) }
        }
    }

    fun dismissQuickSheet() {
        _uiState.update {
            it.copy(
                showQuickSheet = false,
                quickSheetPreselectedBookmark = null
            )
        }
    }

    fun removeBookmarks(uris: Set<VfsUri>) {
        if (uris.isEmpty()) return
        val updated = _uiState.value.bookmarks.filterNot { it.uri in uris }
        saveBookmarks(updated)
        _uiState.update { it.copy(bookmarks = updated) }
    }

    fun removeNavigationHistoryItem(uri: VfsUri) {
        val updated = _uiState.value.navigationHistory.filterNot { it == uri }
        saveNavigationHistory(updated)
        _uiState.update { it.copy(navigationHistory = updated) }
    }

    fun clearNavigationHistory() {
        saveNavigationHistory(emptyList())
        _uiState.update { it.copy(navigationHistory = emptyList()) }
    }

    private fun recordNavigationHistory(uri: VfsUri) {
        val updated =
            (listOf(uri) + _uiState.value.navigationHistory.filterNot { it == uri }).take(50)
        saveNavigationHistory(updated)
        _uiState.update { it.copy(navigationHistory = updated) }
    }

    private fun loadNavigationHistory(): List<VfsUri> {
        val raw = settingsPrefs.getString(KEY_NAV_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            List(arr.length()) { idx -> VfsUri.parse(arr.getString(idx)) }
        }.getOrDefault(emptyList())
    }

    private fun saveNavigationHistory(items: List<VfsUri>) {
        val arr = org.json.JSONArray()
        items.forEach { arr.put(it.toUriString()) }
        settingsPrefs.edit { putString(KEY_NAV_HISTORY, arr.toString()) }
    }

    fun goToPath(side: PaneSide, rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        dismissDialog()

        val currentUri = _uiState.value.paneState(side).uri
        val storageRoot = Environment.getExternalStorageDirectory().absolutePath
        val targetUri = when {
            trimmed.contains("://") -> VfsUri.parse(trimmed)
            trimmed == "~" -> VfsUri.local(storageRoot)
            RemoteVfsProvider.tryResolveDisplayPath(trimmed, currentUri) != null ->
                RemoteVfsProvider.tryResolveDisplayPath(trimmed, currentUri)!!

            trimmed.startsWith("~/") -> VfsUri.local("$storageRoot/${trimmed.removePrefix("~/")}")
            trimmed.startsWith("/") -> {
                val normalized = java.io.File(trimmed).absolutePath
                VfsUri.local(normalized)
            }

            currentUri.scheme == VfsUri.SCHEME_LOCAL -> {
                VfsUri.local(java.io.File(currentUri.path, trimmed).absolutePath)
            }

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
                    emitString(R.string.msg_path_not_found)
                    return@launch
                }
                navigate(side, targetUri, recordHistory = true)
                return@launch
            }

            if (node.isDirectory) {
                navigate(side, targetUri, recordHistory = true)
            } else {
                val parent = vfsManager.parentOf(targetUri)
                if (parent != null) {
                    navigate(side, parent, recordHistory = true, highlightUri = targetUri)
                } else {
                    onItemClick(side, node)
                }
            }
        }
    }

    suspend fun testRemoteStorage(config: RemoteStorageConfig): Result<Unit> = runCatching {
        remoteVfsProvider.testConnection(config)
    }

    fun saveRemoteStorage(config: RemoteStorageConfig) {
        val isNew = _uiState.value.remoteStorages.none { it.id == config.id }
        dismissDialog()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            remoteVfsProvider.invalidateClient(config.id)
            val updated = remoteStorageStore.saveOrUpdate(config)
            _uiState.update { it.copy(remoteStorages = updated) }
            emitString(if (isNew) R.string.msg_remote_added else R.string.msg_remote_updated)
            if (isNew) {
                navigate(_uiState.value.activePane, config.rootVfsUri)
            } else {
                refreshAll(showSpinner = false)
            }
        }
    }

    fun removeRemoteStorage(config: RemoteStorageConfig) {
        dismissDialog()
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            remoteVfsProvider.invalidateClient(config.id)
            val updated = remoteStorageStore.remove(config.id)
            val leftRemoved = isUriUnderRemoteConfig(_uiState.value.leftPane.uri, config.id)
            val rightRemoved = isUriUnderRemoteConfig(_uiState.value.rightPane.uri, config.id)

            _uiState.update { state ->
                val leftFallback =
                    safeFallbackHome(state, PaneSide.LEFT) { isUriUnderRemoteConfig(it, config.id) }
                val rightFallback = safeFallbackHome(state, PaneSide.RIGHT) {
                    isUriUnderRemoteConfig(
                        it,
                        config.id
                    )
                }

                state.copy(
                    remoteStorages = updated,
                    leftPane = if (leftRemoved) {
                        state.leftPane.copy(
                            uri = leftFallback,
                            backStack = emptyList(),
                            forwardStack = emptyList()
                        )
                    } else state.leftPane,
                    rightPane = if (rightRemoved) {
                        state.rightPane.copy(
                            uri = rightFallback,
                            backStack = emptyList(),
                            forwardStack = emptyList()
                        )
                    } else state.rightPane
                )
            }
            if (leftRemoved) refreshPane(PaneSide.LEFT, showSpinner = false)
            if (rightRemoved) refreshPane(PaneSide.RIGHT, showSpinner = false)
            emitString(R.string.msg_remote_removed)
        }
    }

    private fun isUriUnderRemoteConfig(uri: VfsUri, configId: String): Boolean {
        return uri.scheme == VfsUri.SCHEME_REMOTE &&
                uri.path.substringBefore('/') == configId
    }

    fun emitStringMessage(resId: Int) = emitString(resId)

    fun pruneDeadExternalStorages() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val alive = mountedStorageStore.pruneDeadMounts()
            val aliveUris = alive.map { it.treeUri }.toSet()
            _uiState.update { state ->
                val leftFallback =
                    safeFallbackHome(state, PaneSide.LEFT) { isUriUnderRemovedMount(it, aliveUris) }
                val rightFallback = safeFallbackHome(state, PaneSide.RIGHT) {
                    isUriUnderRemovedMount(
                        it,
                        aliveUris
                    )
                }

                val nextLeft = if (isUriUnderRemovedMount(state.leftPane.uri, aliveUris)) {
                    state.leftPane.copy(
                        uri = leftFallback,
                        backStack = emptyList(),
                        forwardStack = emptyList()
                    )
                } else {
                    state.leftPane
                }
                val nextRight = if (isUriUnderRemovedMount(state.rightPane.uri, aliveUris)) {
                    state.rightPane.copy(
                        uri = rightFallback,
                        backStack = emptyList(),
                        forwardStack = emptyList()
                    )
                } else {
                    state.rightPane
                }
                state.copy(
                    mountedStorages = alive,
                    leftPane = nextLeft,
                    rightPane = nextRight
                )
            }
        }
    }

    fun mountExternalStorage(treeUri: android.net.Uri) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val mounted = mountedStorageStore.add(treeUri)
            if (mounted == null) {
                emitString(R.string.msg_external_mount_failed)
                return@launch
            }
            val updated = mountedStorageStore.load()
            _uiState.update { it.copy(mountedStorages = updated) }
            emitString(R.string.msg_external_mounted)
            navigate(_uiState.value.activePane, mounted.rootVfsUri)
        }
    }

    fun unmountExternalStorage(storage: MountedStorage) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val updated = mountedStorageStore.remove(storage.treeUri)
            val aliveUris = updated.map { it.treeUri }.toSet()
            val leftRemoved = isUriUnderRemovedMount(_uiState.value.leftPane.uri, aliveUris)
            val rightRemoved = isUriUnderRemovedMount(_uiState.value.rightPane.uri, aliveUris)

            _uiState.update { state ->
                val leftFallback =
                    safeFallbackHome(state, PaneSide.LEFT) { isUriUnderRemovedMount(it, aliveUris) }
                val rightFallback = safeFallbackHome(state, PaneSide.RIGHT) {
                    isUriUnderRemovedMount(
                        it,
                        aliveUris
                    )
                }

                state.copy(
                    mountedStorages = updated,
                    leftPane = if (leftRemoved) {
                        state.leftPane.copy(
                            uri = leftFallback,
                            backStack = emptyList(),
                            forwardStack = emptyList()
                        )
                    } else state.leftPane,
                    rightPane = if (rightRemoved) {
                        state.rightPane.copy(
                            uri = rightFallback,
                            backStack = emptyList(),
                            forwardStack = emptyList()
                        )
                    } else state.rightPane
                )
            }
            if (leftRemoved) refreshPane(PaneSide.LEFT, showSpinner = false)
            if (rightRemoved) refreshPane(PaneSide.RIGHT, showSpinner = false)
            emitString(R.string.msg_external_unmounted)
        }
    }

    private fun isUriUnderRemovedMount(uri: VfsUri, aliveTreeUris: Set<String>): Boolean {
        if (uri.scheme != VfsUri.SCHEME_SAF) return false
        val encodedTree = uri.path.substringBefore('/')
        val decodedTree = android.net.Uri.decode(encodedTree)
        return decodedTree !in aliveTreeUris
    }

    fun navigate(
        side: PaneSide,
        uri: VfsUri,
        recordHistory: Boolean = true,
        highlightUri: VfsUri? = null,
        restoreScroll: Boolean = false
    ) {
        val highlights = setOfNotNull(highlightUri)
        val current = _uiState.value.paneState(side).uri
        if (current == uri) {
            refreshPane(side, showSpinner = false, highlightUris = highlights)
            return
        }
        updatePane(side) { pane ->
            val nextBack =
                if (recordHistory) (pane.backStack + current).takeLast(50) else pane.backStack
            val targetScroll = if (restoreScroll && highlightUri == null) {
                savedScrollPositionFor(pane.instanceId, uri)
            } else {
                ScrollPosition()
            }
            pane.copy(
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
        }
        _uiState.update { it.copy(activePane = side, isMultiSelectMode = false) }
        recordNavigationHistory(uri)
        refreshPane(
            side = side,
            showSpinner = false,
            isNavigation = true,
            highlightUris = highlights
        )
    }

    fun navigateBack(side: PaneSide = _uiState.value.activePane) {
        val pane = _uiState.value.paneState(side)
        val prev = pane.backStack.lastOrNull() ?: return
        val targetScroll = savedScrollPositionFor(pane.instanceId, prev)
        updatePane(side) {
            it.copy(
                uri = prev,
                backStack = it.backStack.dropLast(1),
                forwardStack = (it.forwardStack + it.uri).takeLast(50),
                isLoading = true,
                isNavigating = true,
                selectedUris = emptySet(),
                highlightRequest = null,
                initialScroll = targetScroll,
                error = null
            )
        }
        _uiState.update { it.copy(isMultiSelectMode = false) }
        recordNavigationHistory(prev)
        refreshPane(side, showSpinner = false, isNavigation = true)
    }

    fun navigateForward(side: PaneSide = _uiState.value.activePane) {
        val pane = _uiState.value.paneState(side)
        val next = pane.forwardStack.lastOrNull() ?: return
        val targetScroll = savedScrollPositionFor(pane.instanceId, next)
        updatePane(side) {
            it.copy(
                uri = next,
                backStack = (it.backStack + it.uri).takeLast(50),
                forwardStack = it.forwardStack.dropLast(1),
                isLoading = true,
                isNavigating = true,
                selectedUris = emptySet(),
                highlightRequest = null,
                initialScroll = targetScroll,
                error = null
            )
        }
        _uiState.update { it.copy(isMultiSelectMode = false) }
        recordNavigationHistory(next)
        refreshPane(side, showSpinner = false, isNavigation = true)
    }

    fun navigateUp(side: PaneSide = _uiState.value.activePane) {
        val parent = vfsManager.parentOf(_uiState.value.paneState(side).uri) ?: return
        navigate(side, parent, recordHistory = true, restoreScroll = true)
    }

    fun swapPanes() {
        _uiState.update { state ->
            state.copy(
                leftPane = state.rightPane.copy(
                    selectedUris = emptySet(),
                    isLoading = false,
                    isNavigating = false
                ),
                rightPane = state.leftPane.copy(
                    selectedUris = emptySet(),
                    isLoading = false,
                    isNavigating = false
                ),
                isMultiSelectMode = false
            )
        }
        refreshAll(showSpinner = false)
    }

    fun refreshPane(
        side: PaneSide,
        showSpinner: Boolean = true,
        isNavigation: Boolean = false,
        highlightUris: Set<VfsUri> = emptySet()
    ) {
        val targetUri = _uiState.value.paneState(side).uri
        val nextToken = (refreshTokens[side] ?: 0L) + 1L
        refreshTokens[side] = nextToken
        refreshJobs[side]?.cancel()

        updatePane(side) { pane ->
            if (pane.uri != targetUri) return@updatePane pane
            pane.copy(
                isRefreshing = showSpinner || pane.isRefreshing,
                isLoading = true,
                isNavigating = isNavigation || pane.isNavigating
            )
        }

        refreshJobs[side] = viewModelScope.launch {
            runCatching {
                val raw = vfsManager.list(targetUri)
                val filtered =
                    if (_uiState.value.showHidden) raw else raw.filterNot { it.name.startsWith(".") }
                val folders = filtered.count { it.isDirectory }
                val files = filtered.size - folders
                val disk = runCatching { vfsManager.diskUsage(targetUri) }.getOrNull()
                val sorted = sortEntries(filtered, _uiState.value.sortMode)
                val parentUri = vfsManager.parentOf(targetUri)
                val entries = if (parentUri != null) {
                    listOf(
                        VfsNode(
                            uri = parentUri,
                            name = "..",
                            isDirectory = true,
                            isParentEntry = true
                        )
                    ) + sorted
                } else {
                    sorted
                }
                Triple(entries, folders to files, disk)
            }.onSuccess { (entries, counts, disk) ->
                if (refreshTokens[side] != nextToken) return@onSuccess
                _uiState.update { state ->
                    val pane = state.paneState(side)
                    if (pane.uri != targetUri) return@update state
                    val validUris = entries.map { it.uri }.toSet()
                    val retained = pane.selectedUris.intersect(validUris)
                    val matchedHighlights = highlightUris.intersect(validUris)
                    val updatedPane = pane.copy(
                        entriesUri = targetUri,
                        entries = entries,
                        folderCount = counts.first,
                        fileCount = counts.second,
                        diskUsage = disk,
                        isRefreshing = false,
                        isLoading = false,
                        isNavigating = false,
                        selectedUris = retained,
                        highlightRequest = if (matchedHighlights.isNotEmpty()) {
                            HighlightRequest(matchedHighlights)
                        } else {
                            pane.highlightRequest
                        },
                        error = null
                    )
                    val shouldExit =
                        state.isMultiSelectMode && state.activePane == side && retained.isEmpty()
                    state.copy(
                        leftPane = if (side == PaneSide.LEFT) updatedPane else state.leftPane,
                        rightPane = if (side == PaneSide.RIGHT) updatedPane else state.rightPane,
                        isMultiSelectMode = !shouldExit && state.isMultiSelectMode
                    )
                }
            }.onFailure { err ->
                if (err is ArchivePasswordCancelledException || err is SshAuthCancelledException) {
                    if (refreshTokens[side] != nextToken) return@onFailure
                    val pane = _uiState.value.paneState(side)
                    if (isNavigation && pane.uri == targetUri && pane.backStack.isNotEmpty()) {
                        val previousUri = pane.backStack.last()
                        updatePane(side) { pane ->
                            pane.copy(
                                uri = previousUri,
                                backStack = pane.backStack.dropLast(1),
                                isRefreshing = false,
                                isLoading = false,
                                isNavigating = false,
                                error = null
                            )
                        }
                        refreshPane(side, showSpinner = false)
                    } else {
                        updatePane(side) { current ->
                            if (current.uri != targetUri) return@updatePane current
                            current.copy(
                                isRefreshing = false,
                                isLoading = false,
                                isNavigating = false
                            )
                        }
                    }
                    return@onFailure
                }
                if (err is kotlinx.coroutines.CancellationException) throw err
                if (refreshTokens[side] != nextToken) return@onFailure
                val parentUri = vfsManager.parentOf(targetUri)
                val fallbackEntries = if (parentUri != null) {
                    listOf(
                        VfsNode(
                            uri = parentUri,
                            name = "..",
                            isDirectory = true,
                            isParentEntry = true
                        )
                    )
                } else {
                    emptyList()
                }
                updatePane(side) { pane ->
                    if (pane.uri != targetUri) return@updatePane pane
                    pane.copy(
                        entriesUri = targetUri,
                        entries = fallbackEntries,
                        folderCount = 0,
                        fileCount = 0,
                        isRefreshing = false,
                        isLoading = false,
                        isNavigating = false,
                        selectedUris = emptySet(),
                        error = err.message ?: "Error"
                    )
                }
            }
        }
    }

    private fun homeKeyFor(side: PaneSide): String =
        if (side == PaneSide.LEFT) KEY_LEFT_HOME_URI else KEY_RIGHT_HOME_URI

    private fun loadHomeUri(side: PaneSide, fallback: VfsUri): VfsUri {
        val raw = settingsPrefs.getString(homeKeyFor(side), null)?.takeIf { it.isNotBlank() }
            ?: return fallback
        return VfsUri.parse(raw)
    }

    private fun safeFallbackHome(
        state: FileManagerUiState,
        side: PaneSide,
        isInvalid: (VfsUri) -> Boolean
    ): VfsUri {
        val candidate = state.homeUri(side)
        return if (isInvalid(candidate)) {
            VfsUri.local(Environment.getExternalStorageDirectory().absolutePath)
        } else {
            candidate
        }
    }

    fun setHomeUri(side: PaneSide, uri: VfsUri) {
        settingsPrefs.edit { putString(homeKeyFor(side), uri.toUriString()) }
        _uiState.update { current ->
            if (side == PaneSide.LEFT) current.copy(leftHomeUri = uri)
            else current.copy(rightHomeUri = uri)
        }
        emitString(R.string.msg_home_updated)
    }

    fun setCurrentAsHome() {
        val state = _uiState.value
        val side = state.activePane
        setHomeUri(side, state.paneState(side).uri)
    }

    fun openSettings() {
        refreshBackendAvailability()
        _uiState.update { it.copy(showSettings = true) }
    }

    fun closeSettings() {
        _uiState.update { it.copy(showSettings = false) }
        refreshAll(showSpinner = false)
    }

    fun syncActivePaneFromOpposite() {
        val state = _uiState.value
        val activePane = state.activePane
        val targetUri = state.paneState(activePane.opposite()).uri
        if (targetUri != state.paneState(activePane).uri) {
            navigate(activePane, targetUri)
        }
    }

    fun selectBackendMode(mode: BackendMode) {
        backendManager.setMode(mode)
        _uiState.update { it.copy(backendMode = mode) }
        viewModelScope.launch {
            val granted = runCatching {
                backendManager.backendFor(mode).requestPermission()
            }.getOrDefault(false)
            refreshBackendAvailability()
            if (!granted && mode != BackendMode.NO_ROOT) {
                emitString(R.string.backend_permission_denied)
            }
            refreshExternalStorages(notifyChanges = false)
            refreshAll(showSpinner = false)
        }
    }

    fun refreshBackendAvailability() {
        viewModelScope.launch {
            val map = BackendMode.entries.associateWith { mode ->
                runCatching { backendManager.backendFor(mode).isAvailable() }.getOrDefault(false)
            }
            _uiState.update { it.copy(backendAvailability = map) }
        }
    }

    fun refreshExternalStorages(notifyChanges: Boolean = false) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val previousDetected = _uiState.value.detectedExternalStorages
            val isPrivileged = backendManager.currentMode != BackendMode.NO_ROOT
            val currentDetected = externalStorageMonitor.scan(isPrivileged)
            val aliveSafMounts = mountedStorageStore.pruneDeadMounts()

            val prevById = previousDetected.associateBy { it.id }
            val currById = currentDetected.associateBy { it.id }
            val added = currentDetected.filter { it.id !in prevById }
            val removed = previousDetected.filter { it.id !in currById }
            val removedPaths = removed.map { it.path }
            val aliveSafUris = aliveSafMounts.map { it.treeUri }.toSet()

            val leftLost =
                isUriUnderRemovedStorage(_uiState.value.leftPane.uri, aliveSafUris, removedPaths)
            val rightLost =
                isUriUnderRemovedStorage(_uiState.value.rightPane.uri, aliveSafUris, removedPaths)

            _uiState.update { state ->
                val leftFallback = safeFallbackHome(state, PaneSide.LEFT) {
                    isUriUnderRemovedStorage(
                        it,
                        aliveSafUris,
                        removedPaths
                    )
                }
                val rightFallback = safeFallbackHome(state, PaneSide.RIGHT) {
                    isUriUnderRemovedStorage(
                        it,
                        aliveSafUris,
                        removedPaths
                    )
                }

                state.copy(
                    detectedExternalStorages = currentDetected,
                    mountedStorages = aliveSafMounts,
                    leftPane = if (leftLost) {
                        state.leftPane.copy(
                            uri = leftFallback,
                            backStack = emptyList(),
                            forwardStack = emptyList()
                        )
                    } else state.leftPane,
                    rightPane = if (rightLost) {
                        state.rightPane.copy(
                            uri = rightFallback,
                            backStack = emptyList(),
                            forwardStack = emptyList()
                        )
                    } else state.rightPane
                )
            }

            if (leftLost) refreshPane(PaneSide.LEFT, showSpinner = false)
            if (rightLost) refreshPane(PaneSide.RIGHT, showSpinner = false)
            refreshDrawerDiskUsages()

            if (notifyChanges) {
                val app = getApplication<Application>()
                added.forEach { vol ->
                    emitMessage(app.getString(R.string.msg_external_storage_connected, vol.label))
                }
                removed.forEach { vol ->
                    emitMessage(app.getString(R.string.msg_external_storage_removed, vol.label))
                }
            }
        }
    }

    fun openDetectedExternalStorage(storage: DetectedExternalStorage): Intent? {
        if (storage.canAccessDirectly) {
            navigate(_uiState.value.activePane, storage.vfsUri)
            return null
        }
        val boundSaf = _uiState.value.mountedStorages.firstOrNull { mount ->
            ExternalStorageMonitor.isSafMountForVolumeRoot(storage, mount)
        }
        if (boundSaf != null) {
            navigate(_uiState.value.activePane, boundSaf.rootVfsUri)
            return null
        }
        return externalStorageMonitor.createSafGrantIntent(storage)
    }

    private fun isUriUnderRemovedStorage(
        uri: VfsUri,
        aliveSafTreeUris: Set<String>,
        removedLocalPaths: List<String>
    ): Boolean {
        if (isUriUnderRemovedMount(uri, aliveSafTreeUris)) return true
        if (uri.scheme == VfsUri.SCHEME_LOCAL) {
            return removedLocalPaths.any { root ->
                uri.path == root || uri.path.startsWith("$root/")
            }
        }
        return false
    }

    val pendingConflict = FileTaskManager.pendingConflict

    fun submitConflictDecision(decision: dev.cubewhy.freefilemanager.task.ConflictDecision) {
        FileTaskManager.submitConflictDecision(decision)
    }

    fun chmodEntry(node: VfsNode, mode: Int, recursive: Boolean) {
        dismissDialog()
        viewModelScope.launch {
            runCatching {
                vfsManager.chmod(node.uri, mode, recursive)
                val updated = vfsManager.stat(node.uri)
                val isSymlink = updated?.permissions?.startsWith("l") == true
                val actualMode = updated?.octalMode?.toIntOrNull(8)
                if (!isSymlink && actualMode != null && (actualMode and 0xFFF) != (mode and 0xFFF)) {
                    emitString(R.string.msg_chmod_ignored_by_fs)
                }
            }.onSuccess {
                refreshAll(showSpinner = false)
            }.onFailure {
                emitMessage(it.message ?: "Error")
            }
        }
    }

    private val scrollPositions = mutableMapOf<Int, LinkedHashMap<VfsUri, ScrollPosition>>()

    fun saveScrollPosition(side: PaneSide, uri: VfsUri, index: Int, offset: Int) {
        val instanceId = _uiState.value.paneState(side).instanceId
        val cache = scrollPositions.getOrPut(instanceId) {
            object : LinkedHashMap<VfsUri, ScrollPosition>(64, 0.75f, true) {
                override fun removeEldestEntry(
                    eldest: MutableMap.MutableEntry<VfsUri, ScrollPosition>?
                ): Boolean = size > 200
            }
        }
        cache[uri] = ScrollPosition(index = index, offset = offset)
    }

    private fun savedScrollPositionFor(instanceId: Int, uri: VfsUri): ScrollPosition {
        return scrollPositions[instanceId]?.get(uri) ?: ScrollPosition()
    }

    fun toggleSelectBySwipe(side: PaneSide, node: VfsNode) {
        if (node.isParentEntry) return
        val state = _uiState.value
        if (!state.isMultiSelectMode || state.activePane != side) {
            enterMultiSelect(side, node.uri)
        } else {
            toggleSelection(side, node.uri)
        }
    }

    fun toggleBookmark(node: VfsNode) {
        val existing = _uiState.value.bookmarks.firstOrNull { it.uri == node.uri }
        if (existing != null) {
            removeBookmark(existing)
            emitString(R.string.msg_bookmark_removed)
        } else {
            addBookmark(node)
        }
    }

    fun setQuickSheetTab(tab: QuickSheetTab) {
        settingsPrefs.edit { putString(KEY_QUICK_SHEET_TAB, tab.name) }
        _uiState.update {
            it.copy(
                lastQuickSheetTab = tab,
                quickSheetInitialTab = tab
            )
        }
    }

    fun openQuickSheet(
        tab: QuickSheetTab? = null,
        preselectedBookmark: VfsUri? = null
    ) {
        val resolvedTab = tab ?: _uiState.value.lastQuickSheetTab
        if (tab != null) {
            settingsPrefs.edit { putString(KEY_QUICK_SHEET_TAB, tab.name) }
        }
        _uiState.update {
            it.copy(
                showQuickSheet = true,
                lastQuickSheetTab = resolvedTab,
                quickSheetInitialTab = resolvedTab,
                quickSheetPreselectedBookmark = preselectedBookmark
            )
        }
    }

    fun renameEntry(side: PaneSide, node: VfsNode, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == node.name) {
            dismissDialog()
            return
        }
        dismissDialog()
        val app = getApplication<Application>()
        var renamedUri: VfsUri? = null

        FileTaskManager.launchTask(
            context = app,
            title = app.getString(R.string.task_renaming),
            onComplete = {
                refreshPane(side, showSpinner = false, highlightUris = setOfNotNull(renamedUri))
                refreshPane(side.opposite(), showSpinner = false)
            },
            onError = { err ->
                refreshAll(showSpinner = false)
                emitMessage(err.message ?: "Error")
            },
            onCancelled = {
                refreshAll(showSpinner = false)
                emitString(R.string.task_cancelled)
            }
        ) { report ->
            val conflictSession = ConflictSession()
            val totalBytes = if (node.isDirectory) {
                vfsManager.calculateTotalBytes(listOf(node))
            } else {
                node.size
            }
            var doneBytes = 0L
            renamedUri = vfsManager.renameWithProgress(
                source = node,
                requestedName = trimmed,
                conflictSession = conflictSession
            ) { name, delta ->
                doneBytes += delta
                report(
                    OperationProgress(
                        currentItem = name,
                        completedBytes = doneBytes,
                        totalBytes = totalBytes,
                        completedItems = 0,
                        totalItems = 1
                    )
                )
            }
        }
    }

    fun addBookmark(node: VfsNode) {
        val bookmark = Bookmark(
            label = node.name,
            uri = node.uri,
            isDirectory = node.isDirectory
        )
        val updated = (_uiState.value.bookmarks.filterNot { it.uri == bookmark.uri }) + bookmark
        saveBookmarks(updated)
        _uiState.update { it.copy(bookmarks = updated) }
        emitString(R.string.msg_bookmark_added)
    }

    fun openBookmark(bookmark: Bookmark) {
        val side = _uiState.value.activePane
        if (bookmark.isDirectory) {
            navigate(side, bookmark.uri)
            return
        }
        val node = VfsNode(
            uri = bookmark.uri,
            name = bookmark.label,
            isDirectory = false
        )
        onItemClick(side, node)
    }

    fun removeBookmark(bookmark: Bookmark) {
        val updated = _uiState.value.bookmarks.filterNot { it.uri == bookmark.uri }
        saveBookmarks(updated)
        _uiState.update { it.copy(bookmarks = updated) }
    }

    private fun loadBookmarks(): List<Bookmark> {
        val orderedRaw = bookmarkPrefs.getString(KEY_BOOKMARKS_ORDERED, null)
        if (orderedRaw != null) {
            return runCatching {
                val arr = org.json.JSONArray(orderedRaw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val label = obj.optString("label")
                        val uriRaw = obj.optString("uri")
                        val isDir = obj.optBoolean("isDirectory", true)
                        if (uriRaw.isNotEmpty()) {
                            add(
                                Bookmark(
                                    label = label,
                                    uri = VfsUri.parse(uriRaw),
                                    isDirectory = isDir
                                )
                            )
                        }
                    }
                }
            }.getOrDefault(emptyList())
        }

        // Legacy fallback from unordered StringSet
        val raw = bookmarkPrefs.getStringSet(KEY_BOOKMARKS, emptySet()).orEmpty()
        return raw.mapNotNull { entry ->
            val parts = entry.split('|', limit = 3)
            when (parts.size) {
                3 -> Bookmark(
                    label = parts[0],
                    isDirectory = parts[1] == "1",
                    uri = VfsUri.parse(parts[2])
                )

                2 -> Bookmark(
                    label = parts[0],
                    isDirectory = true,
                    uri = VfsUri.parse(parts[1])
                )

                else -> null
            }
        }.sortedBy { it.label.lowercase() }
    }

    private fun initDefaultBookmarks() {
        if (bookmarkPrefs.getBoolean("is_default_initialized", false)) return

        val downloadDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        if (downloadDir != null && downloadDir.exists() && downloadDir.isDirectory) {
            val defaultBookmark = Bookmark(
                label = downloadDir.name,
                uri = VfsUri.local(downloadDir.path),
                isDirectory = true
            )

            val existing = loadBookmarks()
            val merged = (existing + defaultBookmark).distinctBy { it.uri.toUriString() }

            saveBookmarks(merged)
        }

        bookmarkPrefs.edit {
            putBoolean("is_default_initialized", true)
        }
    }

    private fun saveBookmarks(list: List<Bookmark>) {
        val deduped = list.distinctBy { it.uri.toUriString() }
        val arr = org.json.JSONArray()
        deduped.forEach { bookmark ->
            arr.put(
                org.json.JSONObject().apply {
                    put("label", bookmark.label)
                    put("uri", bookmark.uri.toUriString())
                    put("isDirectory", bookmark.isDirectory)
                }
            )
        }
        bookmarkPrefs.edit {
            putString(KEY_BOOKMARKS_ORDERED, arr.toString())
            remove(KEY_BOOKMARKS)
        }
    }

    fun showContextSheet(pane: PaneSide, node: VfsNode) {
        if (node.isParentEntry) return
        _uiState.update { it.copy(contextSheet = ContextSheetTarget(pane, node)) }
    }

    fun dismissContextSheet() {
        _uiState.update { it.copy(contextSheet = null) }
    }

    private fun resolveOutermostArchiveParent(archiveUri: VfsUri): VfsUri? {
        var cursor = archiveUri
        while (cursor.scheme == VfsUri.SCHEME_ARCHIVE) {
            val split = cursor.path.lastIndexOf(VfsUri.ARCHIVE_SEPARATOR)
            if (split < 0) return null
            cursor = VfsUri.parse(cursor.path.substring(0, split))
        }
        return vfsManager.parentOf(cursor)
    }

    fun openExtractArchiveDialog(side: PaneSide = _uiState.value.activePane) {
        val currentUri = _uiState.value.paneState(side).uri
        if (currentUri.scheme != VfsUri.SCHEME_ARCHIVE) return
        val split = currentUri.path.lastIndexOf(VfsUri.ARCHIVE_SEPARATOR)
        if (split < 0) return
        val hostUri = VfsUri.parse(currentUri.path.substring(0, split))
        val archiveRootUri = VfsUri.archive(hostUri)
        val defaultDestUri = resolveOutermostArchiveParent(currentUri)
            ?: _uiState.value.paneState(side.opposite()).uri
        openDialog(
            FileDialogState.ExtractArchive(
                pane = side,
                archiveRootUri = archiveRootUri,
                initialDestUri = defaultDestUri
            )
        )
    }

    fun resolvePathInput(rawInput: String, baseUri: VfsUri): VfsUri {
        val trimmed = rawInput.trim()
        val storageRoot = Environment.getExternalStorageDirectory().absolutePath
        return when {
            trimmed.contains("://") -> VfsUri.parse(trimmed)
            trimmed == "~" -> VfsUri.local(storageRoot)
            RemoteVfsProvider.tryResolveDisplayPath(trimmed, baseUri) != null ->
                RemoteVfsProvider.tryResolveDisplayPath(trimmed, baseUri)!!

            trimmed.startsWith("~/") -> VfsUri.local("$storageRoot/${trimmed.removePrefix("~/")}")
            trimmed.startsWith("/") -> VfsUri.local(java.io.File(trimmed).absolutePath)
            baseUri.scheme == VfsUri.SCHEME_LOCAL ->
                VfsUri.local(java.io.File(baseUri.path, trimmed).absolutePath)

            else -> {
                val segments = vfsManager.parseRelativeSegments(trimmed)
                segments?.fold(baseUri) { acc, seg -> vfsManager.resolve(acc, seg) }
                    ?: VfsUri.local(trimmed)
            }
        }
    }

    fun extractArchive(
        sourceSide: PaneSide,
        archiveRootUri: VfsUri,
        rawDestination: String,
        pickedDestinationUri: VfsUri?
    ) {
        val trimmed = rawDestination.trim()
        if (trimmed.isEmpty()) return
        dismissDialog()

        val baseUri = resolveOutermostArchiveParent(archiveRootUri)
            ?: _uiState.value.paneState(sourceSide.opposite()).uri
        val destUri =
            if (pickedDestinationUri != null && pickedDestinationUri.displayPath() == trimmed) {
                pickedDestinationUri
            } else {
                resolvePathInput(trimmed, baseUri)
            }

        val app = getApplication<Application>()
        val highlightedDestUris = java.util.Collections.synchronizedSet(linkedSetOf<VfsUri>())

        FileTaskManager.launchTask(
            context = app,
            title = app.getString(R.string.task_extracting),
            onComplete = {
                val urisToHighlight = highlightedDestUris.toSet()
                val leftMatches = _uiState.value.leftPane.uri == destUri
                val rightMatches = _uiState.value.rightPane.uri == destUri
                refreshPane(
                    PaneSide.LEFT,
                    showSpinner = false,
                    highlightUris = if (leftMatches) urisToHighlight else emptySet()
                )
                refreshPane(
                    PaneSide.RIGHT,
                    showSpinner = false,
                    highlightUris = if (rightMatches) urisToHighlight else emptySet()
                )
                emitString(R.string.msg_extract_done)
            },
            onError = { err ->
                refreshAll(showSpinner = false)
                emitMessage(err.message ?: "Error")
            },
            onCancelled = {
                refreshAll(showSpinner = false)
                emitString(R.string.task_cancelled)
            }
        ) { report ->
            ensureDirectoryExists(destUri)
            if (!vfsManager.isWritable(destUri)) {
                throw UnsupportedOperationException(app.getString(R.string.msg_read_only))
            }

            val entries = vfsManager.list(archiveRootUri).filterNot { it.isParentEntry }
            if (entries.isEmpty()) return@launchTask

            val beforeSnapshot = runCatching {
                vfsManager.list(destUri).associate { it.uri to (it.size to it.lastModified) }
            }.getOrDefault(emptyMap())

            val conflictSession = ConflictSession()
            val totalBytes = vfsManager.calculateTotalBytes(entries)
            var doneBytes = 0L

            for ((index, entry) in entries.withIndex()) {
                vfsManager.copyWithProgress(entry, destUri, conflictSession) { name, delta ->
                    doneBytes += delta
                    report(
                        OperationProgress(
                            currentItem = name,
                            completedBytes = doneBytes,
                            totalBytes = totalBytes,
                            completedItems = index,
                            totalItems = entries.size
                        )
                    )
                }
            }

            highlightedDestUris.addAll(
                detectChangedDestUris(destUri, archiveRootUri, entries, beforeSnapshot)
            )
        }
    }

    private suspend fun ensureDirectoryExists(targetDir: VfsUri) {
        val existing = runCatching { vfsManager.stat(targetDir) }.getOrNull()
        if (existing != null) {
            if (!existing.isDirectory) {
                throw java.io.IOException("Destination is an existing file: ${targetDir.displayPath()}")
            }
            return
        }

        val missingChain = ArrayDeque<Pair<VfsUri, String>>()
        var cursor = targetDir
        while (true) {
            val parent = vfsManager.parentOf(cursor)
                ?: throw java.io.IOException("Destination parent does not exist: ${targetDir.displayPath()}")
            val name = cursor.displayPath().trimEnd('/').substringAfterLast('/')
            if (name.isEmpty()) {
                throw java.io.IOException("Invalid destination directory: ${targetDir.displayPath()}")
            }
            missingChain.addFirst(parent to name)
            val parentStat = runCatching { vfsManager.stat(parent) }.getOrNull()
            if (parentStat != null) {
                if (!parentStat.isDirectory) {
                    throw java.io.IOException("Cannot create directory over existing file: ${parent.displayPath()}")
                }
                break
            }
            cursor = parent
        }

        for ((parent, name) in missingChain) {
            vfsManager.createDirectory(parent, name)
        }
    }

    fun shareNode(node: VfsNode) {
        dismissDialog()
        dismissContextSheet()
        viewModelScope.launch {
            runCatching { SystemFileActions.share(getApplication(), vfsManager, node) }
                .onFailure { emitMessage(it.message ?: "Error") }
        }
    }

    fun openWithSystem(node: VfsNode) {
        dismissDialog()
        dismissContextSheet()
        viewModelScope.launch {
            runCatching { SystemFileActions.openWithSystem(getApplication(), vfsManager, node) }
                .onFailure { emitMessage(it.message ?: "Error") }
        }
    }

    fun activatePane(side: PaneSide) {
        val changed = _uiState.value.activePane != side
        _uiState.update {
            it.copy(
                activePane = side,
                isMultiSelectMode = !changed && it.isMultiSelectMode,
                leftPane = if (changed) it.leftPane.copy(selectedUris = emptySet()) else it.leftPane,
                rightPane = if (changed) it.rightPane.copy(selectedUris = emptySet()) else it.rightPane
            )
        }
        if (changed) {
            refreshPane(side, showSpinner = false)
        }
    }

    fun refreshAll(showSpinner: Boolean = false) {
        refreshPane(PaneSide.LEFT, showSpinner)
        refreshPane(PaneSide.RIGHT, showSpinner)
    }

    fun setSelection(
        side: PaneSide,
        selectedUris: Set<VfsUri>,
        exitIfEmpty: Boolean = true
    ) {
        _uiState.update { state ->
            val updatedPane = state.paneState(side).copy(selectedUris = selectedUris)
            val shouldExit = exitIfEmpty &&
                    state.isMultiSelectMode &&
                    state.activePane == side &&
                    selectedUris.isEmpty()
            state.copy(
                leftPane = if (side == PaneSide.LEFT) updatedPane else state.leftPane,
                rightPane = if (side == PaneSide.RIGHT) updatedPane else state.rightPane,
                isMultiSelectMode = !shouldExit && state.isMultiSelectMode
            )
        }
    }

    fun clearHighlight(side: PaneSide) {
        updatePane(side) { it.copy(highlightRequest = null) }
    }

    fun removeSearchHistoryItem(query: String) {
        val updated = searchHistoryStore.remove(query)
        _uiState.update { it.copy(searchHistory = updated) }
    }

    fun locateSharedUri(uri: android.net.Uri) {
        val targetSide = PaneSide.RIGHT
        refreshJobs[targetSide]?.cancel()
        refreshTokens[targetSide] = (refreshTokens[targetSide] ?: 0L) + 1L

        textEditorSession.hideTemporarily()
        _uiState.update {
            it.copy(
                activePane = targetSide,
                showSettings = false,
                showSearch = false,
                activeViewer = null,
                showQuickSheet = false,
                contextSheet = null,
                dialog = FileDialogState.None,
                isMultiSelectMode = false
            )
        }
        updatePane(targetSide) {
            it.copy(isLoading = true, isNavigating = true, error = null)
        }

        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = SharedUriPathResolver.resolve(
                context = app,
                uri = uri,
                existsCheck = { path ->
                    runCatching { vfsManager.exists(VfsUri.local(path)) }.getOrDefault(false)
                }
            )

            when (result) {
                is UriLocateResult.Located -> {
                    val targetUri = VfsUri.local(result.path)
                    val node = runCatching { vfsManager.stat(targetUri) }.getOrNull()
                    if (node?.isDirectory == true) {
                        navigate(targetSide, targetUri, recordHistory = true)
                    } else {
                        val parentUri = vfsManager.parentOf(targetUri) ?: VfsUri.local("/")
                        navigate(
                            targetSide,
                            parentUri,
                            recordHistory = true,
                            highlightUri = targetUri
                        )
                    }
                }

                is UriLocateResult.AccessDenied,
                is UriLocateResult.VirtualStream,
                is UriLocateResult.Unresolvable -> {
                    val preferredName = when (result) {
                        is UriLocateResult.AccessDenied ->
                            result.displayName ?: java.io.File(result.path).name

                        is UriLocateResult.VirtualStream -> result.displayName
                        is UriLocateResult.Unresolvable -> result.displayName
                    }

                    runCatching {
                        SharedUriPathResolver.copyToTemp(
                            context = app,
                            uri = uri,
                            preferredName = preferredName
                        )
                    }.onSuccess { tempFile ->
                        val tempFileUri = VfsUri.local(tempFile.absolutePath)
                        val tempDirUri = VfsUri.local(tempFile.parentFile!!.absolutePath)
                        navigate(
                            targetSide,
                            tempDirUri,
                            recordHistory = true,
                            highlightUri = tempFileUri
                        )
                        emitString(R.string.msg_locate_copied_to_temp)
                    }.onFailure { err ->
                        updatePane(targetSide) {
                            it.copy(isLoading = false, isNavigating = false)
                        }
                        if (_uiState.value.paneState(targetSide).entries.isEmpty()) {
                            refreshPane(targetSide, showSpinner = false)
                        }
                        emitMessage(err.message ?: app.getString(R.string.msg_locate_failed))
                    }
                }
            }
        }
    }

    suspend fun validateCreatePath(side: PaneSide, rawInput: String): CreatePathCheck {
        val parentUri = _uiState.value.paneState(side).uri
        return runCatching { vfsManager.validateCreatePath(parentUri, rawInput) }
            .getOrDefault(CreatePathCheck.Available)
    }

    fun createEntry(side: PaneSide, rawInput: String, isDirectory: Boolean) {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return
        val parentUri = _uiState.value.paneState(side).uri
        dismissDialog()
        viewModelScope.launch {
            runCatching {
                vfsManager.createNestedEntry(parentUri, trimmed, isDirectory)
            }.onSuccess { result ->
                refreshPane(
                    side,
                    showSpinner = false,
                    highlightUris = setOfNotNull(result.topLevelUri)
                )
                refreshPane(side.opposite(), showSpinner = false)
            }.onFailure {
                emitMessage(it.message ?: "Error")
            }
        }
    }

    fun locateSearchHit(hit: SearchHit) {
        stopSearch()
        val side = _uiState.value.activePane
        val targetDir = vfsManager.parentOf(hit.node.uri) ?: hit.node.uri
        _uiState.update {
            it.copy(
                showSearch = false,
                isFilterVisible = false,
                filterQuery = ""
            )
        }
        navigate(side, targetDir, recordHistory = true, highlightUri = hit.node.uri)
    }

    fun onItemClick(side: PaneSide, node: VfsNode) {
        val state = _uiState.value
        if (state.isMultiSelectMode && state.activePane == side) {
            if (!node.isParentEntry) toggleSelection(side, node.uri)
            return
        }

        if (state.activePane != side) activatePane(side)

        if (node.isBrokenSymlink) {
            emitString(R.string.msg_broken_symlink)
            return
        }

        if (node.isDirectory || node.isParentEntry) {
            navigate(side, node.uri, restoreScroll = node.isParentEntry)
            return
        }

        val opener = fileOpenerRegistry.findDefaultOpener(node)
        if (opener != null) {
            openWithOpener(side, node, opener)
            return
        }

        if (node.uri.scheme == VfsUri.SCHEME_LOCAL) {
            val magicBackend = archiveRegistry.findReadableByMagic(java.io.File(node.uri.path))
            if (magicBackend != null) {
                navigate(side, VfsUri.archive(node.uri))
                return
            }
        }

        _uiState.update { it.copy(dialog = FileDialogState.OpenWith(side, node)) }
    }

    fun createSymlinkToOppositePane(sourceSide: PaneSide, node: VfsNode) {
        val destSide = sourceSide.opposite()
        val destUri = _uiState.value.paneState(destSide).uri
        dismissContextSheet()
        exitMultiSelect()
        if (node.uri.scheme != VfsUri.SCHEME_LOCAL ||
            !vfsManager.isWritable(destUri) ||
            !vfsManager.supportsSymlinks(destUri)
        ) {
            emitString(R.string.msg_symlink_not_supported)
            return
        }
        viewModelScope.launch {
            runCatching {
                vfsManager.createSymlink(destUri, node.name, node.uri.path)
            }.onSuccess { createdUri ->
                refreshPane(sourceSide, showSpinner = false)
                if (_uiState.value.paneState(destSide).uri == destUri) {
                    refreshPane(destSide, showSpinner = false, highlightUris = setOf(createdUri))
                } else {
                    refreshPane(destSide, showSpinner = false)
                }
                emitString(R.string.msg_symlink_created)
            }.onFailure { err ->
                emitMessage(err.message ?: "Error")
            }
        }
    }

    fun createSymlink(side: PaneSide, rawLinkInput: String, targetPath: String) {
        val trimmedLink = rawLinkInput.trim()
        val trimmedTarget = targetPath.trim()
        if (trimmedLink.isEmpty() ||
            trimmedLink == "." ||
            trimmedLink == ".." ||
            trimmedLink == "/" ||
            trimmedLink.endsWith("/") ||
            trimmedLink.contains('\\') ||
            trimmedLink.contains('\u0000') ||
            trimmedTarget.isEmpty() ||
            trimmedTarget.contains('\u0000')
        ) {
            emitString(R.string.msg_invalid_symlink_args)
            return
        }

        val (parentUri, linkName) = if (trimmedLink.startsWith("/")) {
            val file = java.io.File(trimmedLink).absoluteFile
            val parentPath = file.parent
            val name = file.name
            if (parentPath.isNullOrEmpty() || name.isEmpty() || name == "." || name == "..") {
                emitString(R.string.msg_invalid_symlink_args)
                return
            }
            VfsUri.local(parentPath) to name
        } else if (trimmedLink.contains('/')) {
            val segments = vfsManager.parseRelativeSegments(trimmedLink)
            if (segments == null) {
                emitString(R.string.msg_invalid_symlink_args)
                return
            }
            val baseUri = _uiState.value.paneState(side).uri
            val resolvedParent = segments.dropLast(1).fold(baseUri) { acc, seg ->
                vfsManager.resolve(acc, seg)
            }
            resolvedParent to segments.last()
        } else {
            _uiState.value.paneState(side).uri to trimmedLink
        }

        dismissDialog()
        if (!vfsManager.isWritable(parentUri) || !vfsManager.supportsSymlinks(parentUri)) {
            emitString(R.string.msg_symlink_not_supported)
            return
        }
        viewModelScope.launch {
            runCatching {
                vfsManager.createSymlink(parentUri, linkName, trimmedTarget)
            }.onSuccess { createdUri ->
                val leftMatches = _uiState.value.leftPane.uri == parentUri
                val rightMatches = _uiState.value.rightPane.uri == parentUri
                refreshPane(
                    PaneSide.LEFT,
                    showSpinner = false,
                    highlightUris = if (leftMatches) setOf(createdUri) else emptySet()
                )
                refreshPane(
                    PaneSide.RIGHT,
                    showSpinner = false,
                    highlightUris = if (rightMatches) setOf(createdUri) else emptySet()
                )
                emitString(R.string.msg_symlink_created)
            }.onFailure { err ->
                emitMessage(err.message ?: "Error")
            }
        }
    }

    fun navigateToSymlinkTarget(side: PaneSide, node: VfsNode) {
        dismissContextSheet()
        viewModelScope.launch {
            val targetUri = runCatching { vfsManager.resolveSymlinkTarget(node) }.getOrNull()
            if (targetUri == null) {
                emitString(R.string.msg_broken_symlink)
                return@launch
            }
            val targetNode = runCatching { vfsManager.stat(targetUri) }.getOrNull()
            if (targetNode == null || targetNode.isBrokenSymlink) {
                emitString(R.string.msg_broken_symlink)
                return@launch
            }
            if (targetNode.isDirectory) {
                navigate(side, targetUri, recordHistory = true)
            } else {
                val parentUri = vfsManager.parentOf(targetUri)
                if (parentUri != null) {
                    navigate(side, parentUri, recordHistory = true, highlightUri = targetUri)
                } else {
                    emitString(R.string.msg_broken_symlink)
                }
            }
        }
    }

    fun openWithOpener(side: PaneSide, node: VfsNode, opener: FileOpener) {
        dismissDialog()
        dismissContextSheet()
        when (opener) {
            is NavigationOpener -> {
                if (_uiState.value.showSearch) {
                    closeSearch()
                }
                navigate(side, opener.targetUri(node))
            }

            is TextEditorFileOpener -> textEditorSession.openFile(node)
            is ViewerOpener -> {
                val paneEntries = _uiState.value.displayedPaneState(side).entries
                val siblings = if (paneEntries.any { it.uri == node.uri }) {
                    paneEntries.filter {
                        !it.isDirectory && !it.isParentEntry && !it.isBrokenSymlink &&
                                (it.uri == node.uri || opener.matches(it))
                    }
                } else {
                    listOf(node)
                }
                _uiState.update {
                    it.copy(activeViewer = ActiveViewer(node, opener, siblings))
                }
            }
        }
    }

    fun closeViewer() {
        _uiState.update { it.copy(activeViewer = null) }
        refreshAll(showSpinner = false)
    }

    fun enterMultiSelect(side: PaneSide, initialUri: VfsUri? = null) {
        dismissContextSheet()
        _uiState.update { state ->
            val selection = initialUri?.let { setOf(it) } ?: emptySet()
            state.copy(
                activePane = side,
                isMultiSelectMode = true,
                leftPane = if (side == PaneSide.LEFT) state.leftPane.copy(selectedUris = selection)
                else state.leftPane.copy(selectedUris = emptySet()),
                rightPane = if (side == PaneSide.RIGHT) state.rightPane.copy(selectedUris = selection)
                else state.rightPane.copy(selectedUris = emptySet())
            )
        }
    }

    fun exitMultiSelect() {
        _uiState.update {
            it.copy(
                isMultiSelectMode = false,
                leftPane = it.leftPane.copy(selectedUris = emptySet()),
                rightPane = it.rightPane.copy(selectedUris = emptySet())
            )
        }
    }

    fun toggleSelection(side: PaneSide, uri: VfsUri) {
        _uiState.update { state ->
            val pane = state.paneState(side)
            val next =
                if (uri in pane.selectedUris) pane.selectedUris - uri else pane.selectedUris + uri
            val updatedPane = pane.copy(selectedUris = next)
            val shouldExit = state.isMultiSelectMode && state.activePane == side && next.isEmpty()
            state.copy(
                leftPane = if (side == PaneSide.LEFT) updatedPane else state.leftPane,
                rightPane = if (side == PaneSide.RIGHT) updatedPane else state.rightPane,
                isMultiSelectMode = !shouldExit && state.isMultiSelectMode
            )
        }
    }

    fun selectAllInActivePane() {
        val side = _uiState.value.activePane
        val pane = _uiState.value.displayedPaneState(side)
        val selectable = pane.entries.filterNot { it.isParentEntry }.map { it.uri }.toSet()
        val currentSelected = _uiState.value.paneState(side).selectedUris
        val next = if (selectable.isNotEmpty() && currentSelected.size >= selectable.size) {
            emptySet()
        } else {
            selectable
        }
        setSelection(side, next, exitIfEmpty = true)
    }

    fun selectedNodesInActivePane(): List<VfsNode> {
        val pane = _uiState.value.activePaneState
        return pane.entries.filter { it.uri in pane.selectedUris }
    }

    fun openDialog(dialog: FileDialogState) {
        _uiState.update { it.copy(contextSheet = null, dialog = dialog) }
    }

    fun dismissDialog() {
        _uiState.update { it.copy(dialog = FileDialogState.None) }
    }

    fun setSortMode(mode: SortMode) {
        _uiState.update { it.copy(sortMode = mode, dialog = FileDialogState.None) }
        refreshAll(showSpinner = false)
    }

    fun toggleShowHidden() {
        _uiState.update { it.copy(showHidden = !it.showHidden) }
        refreshAll(showSpinner = false)
    }

    fun deleteEntries(targets: List<VfsNode>) {
        if (targets.isEmpty()) return
        dismissDialog()
        exitMultiSelect()
        val app = getApplication<Application>()
        FileTaskManager.launchTask(
            context = app,
            title = app.getString(R.string.task_deleting),
            onComplete = {
                textEditorSession.pruneDeletedBuffers()
                refreshAll(showSpinner = false)
            },
            onError = {
                refreshAll(showSpinner = false)
                emitMessage(it.message ?: "Error")
            },
            onCancelled = {
                refreshAll(showSpinner = false)
                emitString(R.string.task_cancelled)
            }
        ) { report ->
            targets.forEachIndexed { index, node ->
                report(
                    OperationProgress(
                        currentItem = node.name,
                        completedBytes = 0L,
                        totalBytes = 0L,
                        completedItems = index,
                        totalItems = targets.size
                    )
                )
                vfsManager.delete(node.uri)
            }
        }
    }

    fun copyToOppositePane(sourceSide: PaneSide, targets: List<VfsNode>) {
        if (targets.isEmpty()) return
        val destSide = sourceSide.opposite()
        val sourceDir = _uiState.value.paneState(sourceSide).uri
        val destUri = _uiState.value.paneState(destSide).uri
        dismissContextSheet()
        exitMultiSelect()
        if (!vfsManager.isWritable(destUri)) {
            emitString(R.string.msg_read_only)
            return
        }
        val app = getApplication<Application>()
        val highlightedDestUris = java.util.Collections.synchronizedSet(linkedSetOf<VfsUri>())
        FileTaskManager.launchTask(
            context = app,
            title = app.getString(R.string.task_copying),
            onComplete = {
                val urisToHighlight = highlightedDestUris.toSet()
                refreshPane(sourceSide, showSpinner = false)
                if (_uiState.value.paneState(destSide).uri == destUri && urisToHighlight.isNotEmpty()) {
                    refreshPane(destSide, showSpinner = false, highlightUris = urisToHighlight)
                } else {
                    refreshPane(destSide, showSpinner = false)
                }
            },
            onError = {
                refreshAll(showSpinner = false)
                emitMessage(it.message ?: "Error")
            },
            onCancelled = {
                refreshAll(showSpinner = false)
                emitString(R.string.task_cancelled)
            }
        ) { report ->
            val beforeSnapshot = runCatching {
                vfsManager.list(destUri).associate { it.uri to (it.size to it.lastModified) }
            }.getOrDefault(emptyMap())
            val conflictSession = ConflictSession()
            val totalBytes = vfsManager.calculateTotalBytes(targets)
            var doneBytes = 0L
            for ((index, node) in targets.withIndex()) {
                vfsManager.copyWithProgress(node, destUri, conflictSession) { name, delta ->
                    doneBytes += delta
                    report(
                        OperationProgress(
                            currentItem = name,
                            completedBytes = doneBytes,
                            totalBytes = totalBytes,
                            completedItems = index,
                            totalItems = targets.size
                        )
                    )
                }
            }
            highlightedDestUris.addAll(
                detectChangedDestUris(destUri, sourceDir, targets, beforeSnapshot)
            )
        }
    }

    fun moveToOppositePane(sourceSide: PaneSide, targets: List<VfsNode>) {
        if (targets.isEmpty()) return
        val destSide = sourceSide.opposite()
        val sourceDir = _uiState.value.paneState(sourceSide).uri
        val destUri = _uiState.value.paneState(destSide).uri
        dismissContextSheet()
        exitMultiSelect()
        if (!vfsManager.isWritable(destUri)) {
            emitString(R.string.msg_read_only)
            return
        }
        val app = getApplication<Application>()
        val highlightedDestUris = java.util.Collections.synchronizedSet(linkedSetOf<VfsUri>())
        FileTaskManager.launchTask(
            context = app,
            title = app.getString(R.string.task_moving),
            onComplete = {
                val urisToHighlight = highlightedDestUris.toSet()
                textEditorSession.pruneDeletedBuffers()
                refreshPane(sourceSide, showSpinner = false)
                if (_uiState.value.paneState(destSide).uri == destUri && urisToHighlight.isNotEmpty()) {
                    refreshPane(destSide, showSpinner = false, highlightUris = urisToHighlight)
                } else {
                    refreshPane(destSide, showSpinner = false)
                }
            },
            onError = {
                refreshAll(showSpinner = false)
                emitMessage(it.message ?: "Error")
            },
            onCancelled = {
                refreshAll(showSpinner = false)
                emitString(R.string.task_cancelled)
            }
        ) { report ->
            val beforeSnapshot = runCatching {
                vfsManager.list(destUri).associate { it.uri to (it.size to it.lastModified) }
            }.getOrDefault(emptyMap())
            val conflictSession = ConflictSession()
            val totalBytes = vfsManager.calculateTotalBytes(targets)
            var doneBytes = 0L
            for ((index, node) in targets.withIndex()) {
                vfsManager.moveWithProgress(node, destUri, conflictSession) { name, delta ->
                    doneBytes += delta
                    report(
                        OperationProgress(
                            currentItem = name,
                            completedBytes = doneBytes,
                            totalBytes = totalBytes,
                            completedItems = index,
                            totalItems = targets.size
                        )
                    )
                }
            }
            highlightedDestUris.addAll(
                detectChangedDestUris(destUri, sourceDir, targets, beforeSnapshot)
            )
        }
    }

    private suspend fun detectChangedDestUris(
        destUri: VfsUri,
        sourceDir: VfsUri,
        targets: List<VfsNode>,
        beforeSnapshot: Map<VfsUri, Pair<Long, Long>>
    ): Set<VfsUri> {
        val afterEntries = runCatching { vfsManager.list(destUri) }.getOrDefault(emptyList())
        val afterByUri = afterEntries.associateBy { it.uri }
        val expectedUris = targets.map { vfsManager.resolve(destUri, it.name) }.toSet()

        val result = linkedSetOf<VfsUri>()
        for ((uri, _, _, size, lastModified) in afterEntries) {
            val prev = beforeSnapshot[uri]
            if (prev == null) {
                result.add(uri)
            } else if (uri in expectedUris &&
                (size != prev.first || lastModified != prev.second)
            ) {
                result.add(uri)
            }
        }
        if (result.isEmpty() && destUri != sourceDir) {
            result.addAll(expectedUris.filter { it in afterByUri })
        }
        return result
    }

    fun compressEntries(
        side: PaneSide,
        targets: List<VfsNode>,
        backend: ArchiveBackend,
        name: String,
        algorithm: CompressionAlgorithm,
        compressionLevel: Int? = null,
        password: String?,
        splitSizeBytes: Long?
    ) {
        val state = _uiState.value
        if (targets.isEmpty() || name.isBlank() || !backend.capabilities.canCompress) return
        val targetDir = state.paneState(side).uri
        dismissDialog()
        exitMultiSelect()
        if (!vfsManager.isWritable(targetDir)) {
            emitString(R.string.msg_read_only)
            return
        }
        val app = getApplication<Application>()
        val workers = if (state.multithreadedCompression) {
            state.compressionThreads.coerceIn(1, state.maxCompressionThreads)
        } else {
            1
        }
        val request = CompressionRequest(
            sources = targets,
            targetDir = targetDir,
            baseName = name.trim(),
            algorithm = algorithm,
            compressionLevel = compressionLevel,
            workerThreads = workers,
            password = password,
            splitSizeBytes = splitSizeBytes,
            conflictSession = ConflictSession()
        )
        var createdArchiveUri: VfsUri? = null
        FileTaskManager.launchTask(
            context = app,
            title = app.getString(R.string.task_compressing),
            onComplete = {
                refreshPane(
                    side,
                    showSpinner = false,
                    highlightUris = setOfNotNull(createdArchiveUri)
                )
                refreshPane(side.opposite(), showSpinner = false)
            },
            onError = {
                refreshAll(showSpinner = false)
                emitMessage(it.message ?: "Error")
            },
            onCancelled = {
                refreshAll(showSpinner = false)
                emitString(R.string.task_cancelled)
            }
        ) { report ->
            createdArchiveUri = backend.compress(request, vfsManager, report)
        }
    }

    fun hideTaskDialog() = FileTaskManager.hideDialog()
    fun showTaskDialog() = FileTaskManager.showDialog()
    fun cancelCurrentTask() = FileTaskManager.cancelCurrentTask()

    fun emitMessage(text: String) {
        _messages.tryEmit(text)
    }

    private fun emitString(resId: Int) {
        _messages.tryEmit(getApplication<Application>().getString(resId))
    }

    private fun updatePane(side: PaneSide, transform: (PaneState) -> PaneState) {
        _uiState.update { state ->
            if (side == PaneSide.LEFT) state.copy(leftPane = transform(state.leftPane))
            else state.copy(rightPane = transform(state.rightPane))
        }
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

    fun canNavigateUp(side: PaneSide = _uiState.value.activePane): Boolean {
        return vfsManager.parentOf(_uiState.value.paneState(side).uri) != null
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

    fun openFilter() {
        _uiState.update { it.copy(isFilterVisible = true) }
    }

    fun updateFilterQuery(query: String) {
        _uiState.update { it.copy(filterQuery = query) }
    }

    fun bookmarkCurrentDirectory() {
        val currentUri = _uiState.value.activePaneState.uri
        val name = currentUri.displayPath().trimEnd('/').substringAfterLast('/').ifEmpty { "/" }
        addBookmark(VfsNode(uri = currentUri, name = name, isDirectory = true))
    }

    fun selectAllAndEnterMultiSelect() {
        val side = _uiState.value.activePane
        val pane = _uiState.value.displayedPaneState(side)
        val selectable = pane.entries.filterNot { it.isParentEntry }.map { it.uri }.toSet()
        if (selectable.isEmpty()) return
        _uiState.update { state ->
            state.copy(
                isMultiSelectMode = true,
                leftPane = if (side == PaneSide.LEFT) state.leftPane.copy(selectedUris = selectable)
                else state.leftPane.copy(selectedUris = emptySet()),
                rightPane = if (side == PaneSide.RIGHT) state.rightPane.copy(selectedUris = selectable)
                else state.rightPane.copy(selectedUris = emptySet())
            )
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
                val msg = if (err is java.util.regex.PatternSyntaxException) {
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

    fun clearSearchHistory() {
        searchHistoryStore.clear()
        _uiState.update { it.copy(searchHistory = emptyList()) }
    }

    fun openSearchHit(hit: SearchHit) {
        val side = _uiState.value.activePane
        val node = hit.node

        if (node.isBrokenSymlink) {
            emitString(R.string.msg_broken_symlink)
            return
        }

        if (node.isDirectory || node.isParentEntry) {
            closeSearch()
            navigate(side, node.uri)
            return
        }

        val opener = fileOpenerRegistry.findDefaultOpener(node)
        if (opener != null) {
            openWithOpener(side, node, opener)
        } else {
            _uiState.update { it.copy(dialog = FileDialogState.OpenWith(side, node)) }
        }
    }

    val pendingArchivePassword = ArchivePasswordManager.pendingPrompt

    fun submitArchivePassword(password: String) {
        ArchivePasswordManager.submitPassword(password)
    }

    fun cancelArchivePassword() {
        ArchivePasswordManager.cancelPrompt()
    }

    val sshAuthSession = SshAuthInteractionManager.session

    fun submitSshHostKeyDecision(trust: Boolean) {
        SshAuthInteractionManager.submitHostKeyDecision(trust)
    }

    fun submitSshAuthChallenge(answers: Array<String>) {
        SshAuthInteractionManager.submitChallenge(answers)
    }

    fun cancelSshAuth() {
        SshAuthInteractionManager.cancelCurrent()
    }

    fun removeKnownSshHost(hostKeyId: String) {
        sshKnownHostsStore.remove(hostKeyId)
    }

    fun clearKnownSshHosts() {
        sshKnownHostsStore.clear()
    }

    override fun onCleared() {
        thumbnailLoader.clear()
        externalStorageMonitor.stopObserving()
        stopSearch()
        textEditorSession.persistNow()
        SshAuthInteractionManager.cancelCurrent()
        ArchivePasswordManager.clearSession()
        val cacheDir = getApplication<Application>().cacheDir
        Thread {
            SharedUriPathResolver.cleanupTempDir(cacheDir)
        }.start()
    }

    companion object {
        private const val KEY_BOOKMARKS = "custom_bookmarks"
        private const val KEY_LEFT_HOME_URI = "home_uri"
        private const val KEY_RIGHT_HOME_URI = "right_home_uri"
        private const val KEY_NAV_HISTORY = "nav_history"
        private const val KEY_QUICK_SHEET_TAB = "quick_sheet_tab"
        private const val KEY_REMOTE_CHECKSUM = "calculate_checksum_remotely"
        private const val KEY_BOOKMARKS_ORDERED = "custom_bookmarks_ordered_v1"
        private const val KEY_EXTERNAL_STORAGE_ORDER = "external_storage_order_v1"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_IGNORED_UPDATE_TAG = "ignored_update_tag"
        private const val KEY_AUTO_BACKUP_ON_SAVE = "auto_backup_on_save"
        private const val KEY_AUTO_BACKUP_ON_REMOTE = "auto_backup_on_remote"
        const val KEY_BACK_BUTTON_BEHAVIOR = "back_button_behavior"
        private const val KEY_REMOTE_SEARCH = "remote_search_enabled"
        private const val KEY_MULTITHREADED_COMPRESSION = "multithreaded_compression"
        private const val KEY_COMPRESSION_THREADS = "compression_threads"
    }
}