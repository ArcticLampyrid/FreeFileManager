package dev.cubewhy.freefilemanager.picker

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.ui.components.ArchivePasswordDialog
import dev.cubewhy.freefilemanager.ui.components.FilePane
import dev.cubewhy.freefilemanager.ui.components.GoToPathDialog
import dev.cubewhy.freefilemanager.ui.components.LongClickIconButton
import dev.cubewhy.freefilemanager.ui.components.PredictiveBackContainer
import dev.cubewhy.freefilemanager.ui.components.SortDialog
import dev.cubewhy.freefilemanager.ui.components.SshAuthDialog
import dev.cubewhy.freefilemanager.ui.screen.AnimatedPathText
import dev.cubewhy.freefilemanager.ui.screen.AnimatedSelectedCountText
import dev.cubewhy.freefilemanager.ui.screen.SearchScreen
import dev.cubewhy.freefilemanager.ui.theme.FreeFileManagerTheme
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.launch
import java.util.Locale

class VfsFilePickerActivity : ComponentActivity() {
    private val viewModel: VfsPickerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val allowMultiple = intent?.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) == true
        val mimeFilters = buildList {
            intent?.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.let { addAll(it) }
            intent?.type?.takeIf { it.isNotBlank() }?.let { add(it) }
        }.distinct().ifEmpty { listOf("*/*") }

        setContent {
            FreeFileManagerTheme {
                VfsFilePickerScreen(
                    viewModel = viewModel,
                    allowMultiple = allowMultiple,
                    mimeFilters = mimeFilters,
                    onCancel = {
                        setResult(Activity.RESULT_CANCELED)
                        finish()
                    },
                    onConfirm = { returnPickedFiles(it) }
                )
            }
        }
    }

    private fun returnPickedFiles(uris: List<VfsUri>) {
        if (uris.isEmpty()) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        val contentUris = uris.map { VfsContentProvider.buildContentUri(this, it) }
        val result = Intent().apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (contentUris.size == 1) {
                data = contentUris.first()
            } else {
                val clip = ClipData.newRawUri("Selected files", contentUris.first())
                for (i in 1 until contentUris.size) {
                    clip.addItem(ClipData.Item(contentUris[i]))
                }
                clipData = clip
            }
        }
        setResult(Activity.RESULT_OK, result)
        finish()
    }
}

@Composable
private fun VfsFilePickerScreen(
    viewModel: VfsPickerViewModel,
    allowMultiple: Boolean,
    mimeFilters: List<String>,
    onCancel: () -> Unit,
    onConfirm: (List<VfsUri>) -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val archivePasswordPrompt by viewModel.pendingArchivePassword.collectAsState()
    val sshAuthSession by viewModel.sshAuthSession.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val filterFocusRequester = remember { FocusRequester() }
    val pathScrollState = rememberScrollState()

    var rootMenuExpanded by remember { mutableStateOf(false) }
    var overflowMenuExpanded by remember { mutableStateOf(false) }

    val hasSelection = uiState.pane.selectedUris.isNotEmpty()

    LaunchedEffect(Unit) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    LaunchedEffect(uiState.isFilterVisible) {
        if (uiState.isFilterVisible) {
            runCatching { filterFocusRequester.requestFocus() }
        }
    }

    val isPaneBusy = uiState.pane.isLoading || uiState.pane.isNavigating

    BackHandler(
        enabled = !uiState.showSearch &&
                (uiState.isFilterVisible || hasSelection || isPaneBusy || viewModel.canHandleSystemBack())
    ) {
        when {
            uiState.isFilterVisible -> viewModel.toggleFilter()
            hasSelection -> viewModel.clearSelection()
            isPaneBusy -> viewModel.cancelLoading()
            else -> viewModel.handleSystemBack()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shadowElevation = 2.dp
                    ) {
                        AnimatedContent(
                            targetState = hasSelection,
                            transitionSpec = {
                                fadeIn(animationSpec = tween(durationMillis = 160)) togetherWith
                                        fadeOut(animationSpec = tween(durationMillis = 120))
                            },
                            label = "picker_topbar_mode"
                        ) { selectionMode ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .heightIn(min = 52.dp)
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (selectionMode) {
                                    IconButton(onClick = { viewModel.clearSelection() }) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = stringResource(R.string.action_cancel)
                                        )
                                    }
                                    AnimatedSelectedCountText(
                                        count = uiState.pane.selectedUris.size,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        onClick = { onConfirm(uiState.pane.selectedUris.toList()) }
                                    ) {
                                        Icon(Icons.Default.Check, contentDescription = null)
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.action_confirm))
                                    }
                                } else {
                                    IconButton(onClick = onCancel) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = stringResource(R.string.cd_back)
                                        )
                                    }

                                    Box(modifier = Modifier.weight(1f)) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .animateContentSize(
                                                    animationSpec = spring(
                                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                                        stiffness = Spring.StiffnessMediumLow
                                                    )
                                                )
                                                .combinedClickable(
                                                    onClick = { rootMenuExpanded = true },
                                                    onLongClick = {
                                                        haptic.performHapticFeedback(
                                                            HapticFeedbackType.LongPress
                                                        )
                                                        viewModel.setShowGoToPathDialog(true)
                                                    }
                                                )
                                                .pointerInput(pathScrollState) {
                                                    awaitPointerEventScope {
                                                        while (true) {
                                                            val event = awaitPointerEvent()
                                                            if (event.type == PointerEventType.Scroll) {
                                                                val delta =
                                                                    event.changes.firstOrNull()?.scrollDelta
                                                                if (delta != null) {
                                                                    val offset =
                                                                        if (delta.x != 0f) delta.x else delta.y
                                                                    if (offset != 0f) {
                                                                        scope.launch {
                                                                            pathScrollState.scrollBy(
                                                                                offset * 48f
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                },
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            AnimatedPathText(
                                                path = uiState.pane.uri.displayPath(),
                                                scrollState = pathScrollState,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            Icon(
                                                imageVector = Icons.Default.ArrowDropDown,
                                                contentDescription = stringResource(R.string.action_switch_storage)
                                            )
                                        }

                                        DropdownMenu(
                                            expanded = rootMenuExpanded,
                                            onDismissRequest = { rootMenuExpanded = false }
                                        ) {
                                            uiState.storageRoots.forEach { root ->
                                                DropdownMenuItem(
                                                    leadingIcon = {
                                                        Icon(
                                                            root.icon,
                                                            contentDescription = null
                                                        )
                                                    },
                                                    text = {
                                                        Text(
                                                            text = root.label,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                    },
                                                    onClick = {
                                                        rootMenuExpanded = false
                                                        viewModel.navigate(root.uri)
                                                    }
                                                )
                                            }
                                        }
                                    }

                                    LongClickIconButton(
                                        onClick = { viewModel.openSearch() },
                                        onLongClick = { viewModel.toggleFilter() }
                                    ) {
                                        Icon(
                                            Icons.Default.Search,
                                            contentDescription = stringResource(R.string.action_search)
                                        )
                                    }

                                    Box {
                                        IconButton(onClick = { overflowMenuExpanded = true }) {
                                            Icon(
                                                Icons.Default.MoreVert,
                                                contentDescription = stringResource(R.string.cd_topbar_menu)
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = overflowMenuExpanded,
                                            onDismissRequest = { overflowMenuExpanded = false }
                                        ) {
                                            DropdownMenuItem(
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.Refresh,
                                                        contentDescription = null
                                                    )
                                                },
                                                text = { Text(stringResource(R.string.action_refresh)) },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    viewModel.refresh(showSpinner = true)
                                                }
                                            )
                                            DropdownMenuItem(
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.FilterList,
                                                        contentDescription = null
                                                    )
                                                },
                                                text = { Text(stringResource(R.string.action_filter)) },
                                                trailingIcon = if (uiState.isFilterVisible) {
                                                    {
                                                        Icon(
                                                            Icons.Default.Check,
                                                            contentDescription = null
                                                        )
                                                    }
                                                } else null,
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    viewModel.toggleFilter()
                                                }
                                            )
                                            DropdownMenuItem(
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.AutoMirrored.Filled.Sort,
                                                        contentDescription = null
                                                    )
                                                },
                                                text = { Text(stringResource(R.string.action_sort)) },
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    viewModel.setShowSortDialog(true)
                                                }
                                            )
                                            DropdownMenuItem(
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.Visibility,
                                                        contentDescription = null
                                                    )
                                                },
                                                text = { Text(stringResource(R.string.action_hidden_files)) },
                                                trailingIcon = if (uiState.showHidden) {
                                                    {
                                                        Icon(
                                                            Icons.Default.Check,
                                                            contentDescription = null
                                                        )
                                                    }
                                                } else null,
                                                onClick = {
                                                    overflowMenuExpanded = false
                                                    viewModel.toggleShowHidden()
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = uiState.isFilterVisible) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            OutlinedTextField(
                                value = uiState.filterQuery,
                                onValueChange = { viewModel.updateFilterQuery(it) },
                                placeholder = { Text(stringResource(R.string.filter_placeholder)) },
                                singleLine = true,
                                trailingIcon = {
                                    IconButton(onClick = { viewModel.toggleFilter() }) {
                                        Icon(
                                            Icons.Default.Close,
                                            contentDescription = stringResource(R.string.action_cancel)
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .focusRequester(filterFocusRequester)
                            )
                        }
                    }
                }
            },
            bottomBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shadowElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { viewModel.navigateBack() },
                            enabled = !hasSelection && uiState.pane.canGoBack
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back)
                            )
                        }
                        IconButton(
                            onClick = { viewModel.navigateForward() },
                            enabled = !hasSelection && uiState.pane.canGoForward
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = stringResource(R.string.action_forward)
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                        IconButton(
                            onClick = { viewModel.navigateUp() },
                            enabled = !hasSelection && viewModel.canNavigateUp()
                        ) {
                            Icon(
                                imageVector = Icons.Default.ArrowUpward,
                                contentDescription = stringResource(R.string.action_up)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            FilePane(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                state = uiState.displayedPane,
                openerRegistry = viewModel.fileOpenerRegistry,
                thumbnailLoader = viewModel.thumbnailLoader,
                isActive = true,
                isMultiSelectMode = allowMultiple && uiState.isMultiSelectMode,
                enableContextMenu = !hasSelection,
                enableSwipeSelect = allowMultiple,
                isItemEnabled = { node ->
                    matchesMime(node.name, mimeFilters) ||
                            (!hasSelection && viewModel.archiveRegistry.findReadableFor(node.name) != null)
                },
                isItemSwipeSelectable = { node ->
                    !node.isDirectory && !node.isBrokenSymlink && matchesMime(
                        node.name,
                        mimeFilters
                    )
                },
                onActivate = {},
                onRefresh = { viewModel.refresh(showSpinner = true) },
                onItemClick = { node ->
                    when {
                        node.isBrokenSymlink -> Unit
                        node.isDirectory || node.isParentEntry -> {
                            // Disallow navigating into directories while items are selected
                            if (!hasSelection) {
                                viewModel.navigate(node.uri, restoreScroll = node.isParentEntry)
                            }
                        }

                        allowMultiple && hasSelection -> {
                            if (matchesMime(node.name, mimeFilters)) {
                                viewModel.toggleSelection(node.uri)
                            }
                        }

                        !matchesMime(node.name, mimeFilters) &&
                                viewModel.archiveRegistry.findReadableFor(node.name) != null -> {
                            viewModel.navigate(VfsUri.archive(node.uri))
                        }

                        else -> onConfirm(listOf(node.uri))
                    }
                },
                onItemContextMenu = { node ->
                    if (hasSelection) return@FilePane
                    if (!node.isDirectory && viewModel.archiveRegistry.findReadableFor(node.name) != null) {
                        viewModel.navigate(VfsUri.archive(node.uri))
                    } else if (allowMultiple && !node.isDirectory && matchesMime(
                            node.name,
                            mimeFilters
                        )
                    ) {
                        viewModel.toggleSelection(node.uri)
                    }
                },
                onSwipeSelect = { node ->
                    if (allowMultiple && !node.isDirectory && matchesMime(node.name, mimeFilters)) {
                        viewModel.toggleSelection(node.uri)
                    }
                },
                onSelectionChange = { selected, exitIfEmpty ->
                    viewModel.setSelection(selected, exitIfEmpty)
                },
                onHighlightConsumed = { viewModel.clearHighlight() },
                onScrollPositionChanged = { uri, index, offset ->
                    viewModel.saveScrollPosition(uri, index, offset)
                }
            )
        }

        if (uiState.showSearch) {
            PredictiveBackContainer(onBack = { viewModel.closeSearch() }) {
                SearchScreen(
                    rootUri = uiState.pane.uri,
                    includeHidden = uiState.showHidden,
                    history = uiState.searchHistory,
                    progress = uiState.searchProgress,
                    openerRegistry = viewModel.fileOpenerRegistry,
                    thumbnailLoader = viewModel.thumbnailLoader,
                    onStartSearch = { viewModel.startSearch(it) },
                    onStopSearch = { viewModel.stopSearch() },
                    onRemoveHistoryItem = { viewModel.removeSearchHistoryItem(it) },
                    onClearHistory = { viewModel.clearSearchHistory() },
                    onOpenHit = { hit ->
                        val node = hit.node
                        when {
                            node.isBrokenSymlink -> Unit
                            node.isDirectory || node.isParentEntry -> {
                                viewModel.closeSearch()
                                viewModel.navigate(node.uri)
                            }

                            matchesMime(node.name, mimeFilters) -> {
                                viewModel.closeSearch()
                                onConfirm(listOf(node.uri))
                            }

                            viewModel.archiveRegistry.findReadableFor(node.name) != null -> {
                                viewModel.closeSearch()
                                viewModel.navigate(VfsUri.archive(node.uri))
                            }

                            else -> viewModel.locateSearchHit(hit)
                        }
                    },
                    onLocateHit = { viewModel.locateSearchHit(it) },
                    onBack = { viewModel.closeSearch() }
                )
            }
        }
    }

    if (uiState.showGoToPathDialog) {
        GoToPathDialog(
            initialPath = uiState.pane.uri.displayPath(),
            onDismiss = { viewModel.setShowGoToPathDialog(false) },
            onConfirm = { input -> viewModel.goToPath(input) }
        )
    }

    if (uiState.showSortDialog) {
        SortDialog(
            current = uiState.sortMode,
            onDismiss = { viewModel.setShowSortDialog(false) },
            onSelect = { viewModel.setSortMode(it) }
        )
    }

    archivePasswordPrompt?.let { prompt ->
        ArchivePasswordDialog(
            prompt = prompt,
            onSubmit = { viewModel.submitArchivePassword(it) },
            onCancel = { viewModel.cancelArchivePassword() }
        )
    }

    sshAuthSession?.takeIf { it.isVisible }?.let { session ->
        SshAuthDialog(
            state = session,
            onHostKeyDecision = { viewModel.submitSshHostKeyDecision(it) },
            onSubmitChallenge = { viewModel.submitSshAuthChallenge(it) },
            onCancel = { viewModel.cancelSshAuth() }
        )
    }
}

private fun matchesMime(fileName: String, filters: List<String>): Boolean {
    if (filters.any { it == "*/*" }) return true
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
    val mime = if (ext.isEmpty()) {
        "application/octet-stream"
    } else {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
    return filters.any { pattern ->
        when {
            pattern.endsWith("/*") -> mime.startsWith(pattern.removeSuffix("*"))
            else -> mime.equals(pattern, ignoreCase = true)
        }
    }
}