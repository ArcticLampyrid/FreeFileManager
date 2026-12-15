package dev.cubewhy.freefilemanager.ui.screen

import android.os.Environment
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.editor.TextEditorScreen
import dev.cubewhy.freefilemanager.server.FileServerScreen
import dev.cubewhy.freefilemanager.ui.components.ArchivePasswordDialog
import dev.cubewhy.freefilemanager.ui.components.ChecksumDialog
import dev.cubewhy.freefilemanager.ui.components.ChmodDialog
import dev.cubewhy.freefilemanager.ui.components.CompressDialog
import dev.cubewhy.freefilemanager.ui.components.ConfirmDeleteDialog
import dev.cubewhy.freefilemanager.ui.components.CreateEntryDialog
import dev.cubewhy.freefilemanager.ui.components.CreateSymlinkDialog
import dev.cubewhy.freefilemanager.ui.components.DirectoryPickerRoot
import dev.cubewhy.freefilemanager.ui.components.ExtractArchiveDialog
import dev.cubewhy.freefilemanager.ui.components.FileConflictDialog
import dev.cubewhy.freefilemanager.ui.components.FileContextBottomSheet
import dev.cubewhy.freefilemanager.ui.components.GoToPathDialog
import dev.cubewhy.freefilemanager.ui.components.OpenWithDialog
import dev.cubewhy.freefilemanager.ui.components.PredictiveBackContainer
import dev.cubewhy.freefilemanager.ui.components.RemoteStorageDialog
import dev.cubewhy.freefilemanager.ui.components.RenameDialog
import dev.cubewhy.freefilemanager.ui.components.SortDialog
import dev.cubewhy.freefilemanager.ui.components.SshAuthDialog
import dev.cubewhy.freefilemanager.ui.components.TaskProgressDialog
import dev.cubewhy.freefilemanager.ui.components.UpdateAvailableDialog
import dev.cubewhy.freefilemanager.ui.state.ExternalStorageEntry
import dev.cubewhy.freefilemanager.ui.state.FileDialogState
import dev.cubewhy.freefilemanager.ui.state.FileManagerViewModel
import dev.cubewhy.freefilemanager.vfs.ExternalStorageKind
import dev.cubewhy.freefilemanager.vfs.ExternalStorageMonitor
import dev.cubewhy.freefilemanager.vfs.VfsUri

@Composable
internal fun rememberDirectoryPickerRoots(
    viewModel: FileManagerViewModel
): List<DirectoryPickerRoot> {
    val uiState by viewModel.uiState.collectAsState()
    val storageRoot = Environment.getExternalStorageDirectory().absolutePath
    val internalUri = remember(storageRoot) { VfsUri.local(storageRoot) }
    val rootUri = remember { VfsUri.local("/") }
    val internalLabel = stringResource(R.string.bookmark_internal_storage)
    val rootLabel = stringResource(R.string.bookmark_root)
    val orderedExternalStorages = uiState.orderedExternalStorages

    return remember(
        internalUri,
        rootUri,
        internalLabel,
        rootLabel,
        orderedExternalStorages,
        uiState.mountedStorages,
        uiState.remoteStorages
    ) {
        buildList {
            add(
                DirectoryPickerRoot(
                    id = "internal",
                    label = internalLabel,
                    subtitle = internalUri.displayPath(),
                    uri = internalUri,
                    icon = Icons.Default.Folder
                )
            )
            add(
                DirectoryPickerRoot(
                    id = "root",
                    label = rootLabel,
                    subtitle = rootUri.displayPath(),
                    uri = rootUri,
                    icon = Icons.Default.Folder
                )
            )
            orderedExternalStorages.forEach { entry ->
                when (entry) {
                    is ExternalStorageEntry.Detected -> {
                        val storage = entry.storage
                        val boundSaf = uiState.mountedStorages.firstOrNull { mount ->
                            ExternalStorageMonitor.isSafMountForVolumeRoot(storage, mount)
                        }
                        val targetUri = when {
                            storage.canAccessDirectly -> storage.vfsUri
                            boundSaf != null -> boundSaf.rootVfsUri
                            else -> null
                        }
                        if (targetUri != null) {
                            add(
                                DirectoryPickerRoot(
                                    id = entry.orderKey,
                                    label = storage.label,
                                    subtitle = storage.path,
                                    uri = targetUri,
                                    icon = if (storage.kind == ExternalStorageKind.USB) {
                                        Icons.Default.Usb
                                    } else {
                                        Icons.Default.SdStorage
                                    }
                                )
                            )
                        }
                    }

                    is ExternalStorageEntry.ManualSaf -> {
                        val storage = entry.storage
                        add(
                            DirectoryPickerRoot(
                                id = entry.orderKey,
                                label = storage.label,
                                subtitle = storage.rootVfsUri.displayPath(),
                                uri = storage.rootVfsUri,
                                icon = Icons.Default.SdStorage
                            )
                        )
                    }
                }
            }
            uiState.remoteStorages.forEach { remote ->
                add(
                    DirectoryPickerRoot(
                        id = "remote:${remote.id}",
                        label = remote.displayName,
                        subtitle = remote.subtitle,
                        uri = remote.rootVfsUri,
                        icon = viewModel.remoteProtocolRegistry
                            .findById(remote.protocolId)?.icon
                            ?: Icons.Default.CloudQueue
                    )
                )
            }
        }
    }
}

@Composable
internal fun FileManagerOverlays(
    viewModel: FileManagerViewModel,
    directoryPickerRoots: List<DirectoryPickerRoot>
) {
    val uiState by viewModel.uiState.collectAsState()
    val editorState by viewModel.textEditorSession.state.collectAsState()
    val knownSshHosts by viewModel.sshKnownHosts.collectAsState()

    if (uiState.showSettings) {
        PredictiveBackContainer(onBack = { viewModel.closeSettings() }) {
            SettingsScreen(
                selectedMode = uiState.backendMode,
                availability = uiState.backendAvailability,
                customSuPath = uiState.customSuPath,
                leftHomeUri = uiState.leftHomeUri,
                rightHomeUri = uiState.rightHomeUri,
                showHidden = uiState.showHidden,
                vfsManager = viewModel.vfsManager,
                calculateChecksumRemotely = uiState.calculateChecksumRemotely,
                autoCheckUpdates = uiState.autoCheckUpdates,
                isCheckingUpdate = uiState.isCheckingUpdate,
                autoBackupOnSave = uiState.autoBackupOnSave,
                autoBackupOnRemote = uiState.autoBackupOnRemote,
                backButtonBehavior = uiState.backButtonBehavior,
                storageRoots = directoryPickerRoots,
                remoteSearchEnabled = uiState.remoteSearchEnabled,
                multithreadedCompression = uiState.multithreadedCompression,
                compressionThreads = uiState.compressionThreads,
                maxCompressionThreads = uiState.maxCompressionThreads,
                knownSshHosts = knownSshHosts,
                onRemoveKnownSshHost = { viewModel.removeKnownSshHost(it) },
                onClearKnownSshHosts = { viewModel.clearKnownSshHosts() },
                onMessage = { viewModel.emitMessage(it) },
                onSelectMode = { viewModel.selectBackendMode(it) },
                onSetCustomSuPath = { viewModel.setCustomSuPath(it) },
                onSetHomeUri = { side, uri -> viewModel.setHomeUri(side, uri) },
                onToggleRemoteChecksum = { viewModel.setCalculateChecksumRemotely(it) },
                onToggleAutoCheckUpdates = { viewModel.setAutoCheckUpdates(it) },
                onToggleAutoBackupOnSave = { viewModel.setAutoBackupOnSave(it) },
                onToggleAutoBackupOnRemote = { viewModel.setAutoBackupOnRemote(it) },
                onToggleRemoteSearch = { viewModel.setRemoteSearchEnabled(it) },
                onToggleMultithreadedCompression = { viewModel.setMultithreadedCompression(it) },
                onSetCompressionThreads = { viewModel.setCompressionThreads(it) },
                onSelectBackButtonBehavior = { viewModel.setBackButtonBehavior(it) },
                onCheckForUpdates = { viewModel.checkForUpdates(manual = true) },
                onBack = { viewModel.closeSettings() }
            )
        }
    }

    if (uiState.showServer) {
        PredictiveBackContainer(onBack = { viewModel.closeServer() }) {
            FileServerScreen(
                activePaneUri = uiState.activePaneState.uri,
                vfsManager = viewModel.vfsManager,
                showHidden = uiState.showHidden,
                storageRoots = directoryPickerRoots,
                onMessage = { viewModel.emitMessage(it) },
                onBack = { viewModel.closeServer() }
            )
        }
    }

    if (uiState.showSearch) {
        PredictiveBackContainer(
            enabled = uiState.activeViewer == null &&
                    !editorState.isVisible &&
                    uiState.dialog == FileDialogState.None,
            onBack = { viewModel.closeSearch() }
        ) {
            SearchScreen(
                rootUri = uiState.activePaneState.uri,
                includeHidden = uiState.showHidden,
                history = uiState.searchHistory,
                progress = uiState.searchProgress,
                openerRegistry = viewModel.fileOpenerRegistry,
                thumbnailLoader = viewModel.thumbnailLoader,
                onStartSearch = { viewModel.startSearch(it) },
                onStopSearch = { viewModel.stopSearch() },
                onRemoveHistoryItem = { viewModel.removeSearchHistoryItem(it) },
                onClearHistory = { viewModel.clearSearchHistory() },
                onOpenHit = { viewModel.openSearchHit(it) },
                onLocateHit = { viewModel.locateSearchHit(it) },
                onBack = { viewModel.closeSearch() }
            )
        }
    }

    if (editorState.isVisible) {
        TextEditorScreen(
            session = viewModel.textEditorSession,
            vfsManager = viewModel.vfsManager,
            openerRegistry = viewModel.fileOpenerRegistry,
            thumbnailLoader = viewModel.thumbnailLoader,
            showHidden = uiState.showHidden,
            fallbackSaveDir = uiState.activePaneState.uri,
            storageRoots = directoryPickerRoots,
            initialSortMode = uiState.sortMode
        )
    }

    val activeViewer = uiState.activeViewer
    if (activeViewer != null) {
        PredictiveBackContainer(
            containerColor = if (activeViewer.opener.transparentContainer) {
                Color.Transparent
            } else {
                MaterialTheme.colorScheme.background
            },
            onBack = { viewModel.closeViewer() }
        ) {
            activeViewer.opener.Content(
                node = activeViewer.node,
                siblings = activeViewer.siblings,
                vfsManager = viewModel.vfsManager,
                onClose = { viewModel.closeViewer() },
                onMessage = { viewModel.emitMessage(it) }
            )
        }
    }
}

@Composable
internal fun FileManagerContextSheet(viewModel: FileManagerViewModel) {
    val uiState by viewModel.uiState.collectAsState()

    uiState.contextSheet?.let { sheet ->
        val isBookmarked = uiState.bookmarks.any { it.uri == sheet.node.uri }
        val oppositePane = sheet.pane.opposite()
        val oppositeSupportsSymlink =
            viewModel.vfsManager.supportsSymlinks(uiState.paneState(oppositePane).uri)
        val currentSupportsSymlink =
            viewModel.vfsManager.supportsSymlinks(uiState.paneState(sheet.pane).uri)
        val canCreateSymlink = sheet.node.uri.scheme == VfsUri.SCHEME_LOCAL &&
                (oppositeSupportsSymlink || currentSupportsSymlink)
        val dialogPane = if (oppositeSupportsSymlink) oppositePane else sheet.pane

        FileContextBottomSheet(
            pane = sheet.pane,
            node = sheet.node,
            canChangePermissions = viewModel.vfsManager.supportsChmod(sheet.node.uri),
            canCreateSymlink = canCreateSymlink,
            isBookmarked = isBookmarked,
            onDismiss = { viewModel.dismissContextSheet() },
            onCopy = { viewModel.copyToOppositePane(sheet.pane, listOf(sheet.node)) },
            onMove = { viewModel.moveToOppositePane(sheet.pane, listOf(sheet.node)) },
            onRename = {
                viewModel.openDialog(FileDialogState.Rename(sheet.pane, sheet.node))
            },
            onDelete = {
                viewModel.openDialog(FileDialogState.DeleteConfirm(sheet.pane, listOf(sheet.node)))
            },
            onMultiSelect = { viewModel.enterMultiSelect(sheet.pane, sheet.node.uri) },
            onOpenWith = {
                viewModel.openDialog(FileDialogState.OpenWith(sheet.pane, sheet.node))
            },
            onCompress = {
                viewModel.openDialog(FileDialogState.Compress(sheet.pane, listOf(sheet.node)))
            },
            onPermissions = {
                viewModel.openDialog(FileDialogState.Chmod(sheet.node))
            },
            onToggleBookmark = {
                viewModel.dismissContextSheet()
                viewModel.toggleBookmark(sheet.node)
            },
            onShare = { viewModel.shareNode(sheet.node) },
            onChecksum = {
                viewModel.openDialog(FileDialogState.Checksum(sheet.node))
            },
            onGoToTarget = { viewModel.navigateToSymlinkTarget(sheet.pane, sheet.node) },
            onCreateSymlink = {
                viewModel.createSymlinkToOppositePane(sheet.pane, sheet.node)
            },
            onCreateSymlinkCustom = {
                viewModel.openDialog(
                    FileDialogState.CreateSymlink(
                        pane = dialogPane,
                        initialTargetPath = sheet.node.uri.path,
                        initialLinkName = sheet.node.name
                    )
                )
            }
        )
    }
}

@Composable
internal fun FileManagerDialogs(
    viewModel: FileManagerViewModel,
    directoryPickerRoots: List<DirectoryPickerRoot>
) {
    val uiState by viewModel.uiState.collectAsState()
    val activeTask by viewModel.taskState.collectAsState()
    val pendingConflict by viewModel.pendingConflict.collectAsState()
    val pendingArchivePassword by viewModel.pendingArchivePassword.collectAsState()
    val sshAuthSession by viewModel.sshAuthSession.collectAsState()
    val resources = LocalResources.current

    val visibleSshAuth = sshAuthSession?.takeIf { it.isVisible }
    val archivePasswordPrompt = pendingArchivePassword
    val conflict = pendingConflict

    if (archivePasswordPrompt != null) {
        ArchivePasswordDialog(
            prompt = archivePasswordPrompt,
            onSubmit = { viewModel.submitArchivePassword(it) },
            onCancel = { viewModel.cancelArchivePassword() }
        )
    } else if (conflict != null) {
        FileConflictDialog(
            prompt = conflict,
            onDecision = { viewModel.submitConflictDecision(it) },
            onCancelTask = { viewModel.cancelCurrentTask() }
        )
    } else if (visibleSshAuth == null) {
        val visibleTask = activeTask?.takeIf { !it.isHidden }
        if (visibleTask != null) {
            TaskProgressDialog(
                task = visibleTask,
                onHide = { viewModel.hideTaskDialog() },
                onCancel = { viewModel.cancelCurrentTask() }
            )
        }
    }

    when (val dialog = uiState.dialog) {
        FileDialogState.None -> Unit
        is FileDialogState.Create -> CreateEntryDialog(
            existingEntries = uiState.paneState(dialog.pane).entries,
            onValidatePath = { input -> viewModel.validateCreatePath(dialog.pane, input) },
            onDismiss = { viewModel.dismissDialog() },
            onCreate = { name, isDir -> viewModel.createEntry(dialog.pane, name, isDir) }
        )

        is FileDialogState.DeleteConfirm -> ConfirmDeleteDialog(
            targets = dialog.targets,
            openerRegistry = viewModel.fileOpenerRegistry,
            thumbnailLoader = viewModel.thumbnailLoader,
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { viewModel.deleteEntries(dialog.targets) }
        )

        is FileDialogState.OpenWith -> OpenWithDialog(
            node = dialog.node,
            openers = viewModel.fileOpenerRegistry.openWithOpeners(),
            onDismiss = { viewModel.dismissDialog() },
            onSelectOpener = { opener ->
                viewModel.openWithOpener(
                    dialog.pane,
                    dialog.node,
                    opener
                )
            },
            onOpenWithSystem = { viewModel.openWithSystem(dialog.node) }
        )

        is FileDialogState.Rename -> RenameDialog(
            node = dialog.node,
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { newName -> viewModel.renameEntry(dialog.pane, dialog.node, newName) }
        )

        is FileDialogState.Compress -> CompressDialog(
            defaultName = if (dialog.targets.size == 1) dialog.targets.first().name else "archive",
            backends = viewModel.archiveRegistry.compressibleBackends(dialog.targets),
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { backend, name, algorithm, compressionLevel, password, splitBytes ->
                viewModel.compressEntries(
                    side = dialog.pane,
                    targets = dialog.targets,
                    backend = backend,
                    name = name,
                    algorithm = algorithm,
                    compressionLevel = compressionLevel,
                    password = password,
                    splitSizeBytes = splitBytes
                )
            }
        )

        is FileDialogState.CreateSymlink -> CreateSymlinkDialog(
            parentDisplayPath = uiState.paneState(dialog.pane).uri.displayPath(),
            initialLinkName = dialog.initialLinkName,
            initialTargetPath = dialog.initialTargetPath,
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { linkName, targetPath ->
                viewModel.createSymlink(dialog.pane, linkName, targetPath)
            }
        )

        is FileDialogState.Chmod -> ChmodDialog(
            node = dialog.node,
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { mode, recursive -> viewModel.chmodEntry(dialog.node, mode, recursive) }
        )

        is FileDialogState.GoToPath -> GoToPathDialog(
            initialPath = dialog.initialPath,
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { input -> viewModel.goToPath(dialog.pane, input) }
        )

        FileDialogState.Sort -> SortDialog(
            current = uiState.sortMode,
            onDismiss = { viewModel.dismissDialog() },
            onSelect = { viewModel.setSortMode(it) }
        )

        is FileDialogState.RemoteStorageEditor -> RemoteStorageDialog(
            initial = dialog.editing,
            registry = viewModel.remoteProtocolRegistry,
            onDismiss = { viewModel.dismissDialog() },
            onTestConnection = { config -> viewModel.testRemoteStorage(config) },
            onSave = { config -> viewModel.saveRemoteStorage(config) },
            onDelete = if (dialog.editing != null) {
                { config -> viewModel.removeRemoteStorage(config) }
            } else {
                null
            }
        )

        is FileDialogState.Checksum -> ChecksumDialog(
            node = dialog.node,
            onCalculate = { algorithm, onProgress ->
                viewModel.calculateChecksum(dialog.node, algorithm, onProgress)
            },
            onDismiss = { viewModel.dismissDialog() },
            onCopied = { algorithm ->
                viewModel.emitMessage(
                    resources.getString(
                        R.string.msg_checksum_copied,
                        algorithm.displayName
                    )
                )
            }
        )

        is FileDialogState.ExtractArchive -> ExtractArchiveDialog(
            initialDestUri = dialog.initialDestUri,
            showHidden = uiState.showHidden,
            vfsManager = viewModel.vfsManager,
            storageRoots = directoryPickerRoots,
            onResolvePath = { input ->
                viewModel.resolvePathInput(input, dialog.initialDestUri)
            },
            onDismiss = { viewModel.dismissDialog() },
            onConfirm = { rawPath, pickedUri ->
                viewModel.extractArchive(
                    sourceSide = dialog.pane,
                    archiveRootUri = dialog.archiveRootUri,
                    rawDestination = rawPath,
                    pickedDestinationUri = pickedUri
                )
            }
        )
    }

    if (visibleSshAuth != null) {
        SshAuthDialog(
            state = visibleSshAuth,
            onHostKeyDecision = { viewModel.submitSshHostKeyDecision(it) },
            onSubmitChallenge = { viewModel.submitSshAuthChallenge(it) },
            onCancel = { viewModel.cancelSshAuth() }
        )
    }

    uiState.pendingUpdate?.let { update ->
        UpdateAvailableDialog(
            currentVersion = update.currentVersion,
            release = update.release,
            onDismiss = { viewModel.dismissUpdateDialog() },
            onIgnoreVersion = { viewModel.ignoreUpdateVersion(update.release.tagName) },
            onOpenLinkFailed = { viewModel.emitStringMessage(R.string.about_open_link_failed) }
        )
    }
}