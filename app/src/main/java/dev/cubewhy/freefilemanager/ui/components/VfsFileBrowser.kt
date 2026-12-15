package dev.cubewhy.freefilemanager.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.ui.screen.AnimatedPathText
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import kotlinx.coroutines.launch

@Composable
fun StorageRootPathSelector(
    path: String,
    storageRoots: List<DirectoryPickerRoot>,
    onSelectRoot: (VfsUri) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    onLongClick: (() -> Unit)? = null
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val pathScrollState = rememberScrollState()
    var rootMenuExpanded by remember { mutableStateOf(false) }
    val hasRoots = storageRoots.isNotEmpty()

    Box(modifier = modifier) {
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
                    enabled = hasRoots || onLongClick != null,
                    onClick = {
                        if (hasRoots) {
                            rootMenuExpanded = true
                        } else {
                            onLongClick?.invoke()
                        }
                    },
                    onLongClick = onLongClick?.let { callback ->
                        {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            callback()
                        }
                    }
                )
                .pointerInput(pathScrollState) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Scroll) {
                                val delta = event.changes.firstOrNull()?.scrollDelta
                                if (delta != null) {
                                    val offset = if (delta.x != 0f) delta.x else delta.y
                                    if (offset != 0f) {
                                        scope.launch {
                                            pathScrollState.scrollBy(offset * 48f)
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f, fill = false)) {
                if (title != null) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                AnimatedPathText(
                    path = path,
                    scrollState = pathScrollState
                )
            }
            if (hasRoots) {
                Icon(
                    imageVector = Icons.Default.ArrowDropDown,
                    contentDescription = stringResource(R.string.action_switch_storage)
                )
            }
        }

        if (hasRoots) {
            DropdownMenu(
                expanded = rootMenuExpanded,
                onDismissRequest = { rootMenuExpanded = false }
            ) {
                storageRoots.forEach { root ->
                    DropdownMenuItem(
                        leadingIcon = {
                            Icon(
                                imageVector = root.icon,
                                contentDescription = null
                            )
                        },
                        text = {
                            Column {
                                Text(
                                    text = root.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (!root.subtitle.isNullOrBlank()) {
                                    Text(
                                        text = root.subtitle,
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        },
                        onClick = {
                            rootMenuExpanded = false
                            onSelectRoot(root.uri)
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun VfsBrowserOverflowMenu(
    showHidden: Boolean,
    onRefresh: () -> Unit,
    onOpenSort: () -> Unit,
    onToggleShowHidden: () -> Unit,
    isFilterVisible: Boolean? = null,
    onToggleFilter: (() -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = stringResource(R.string.cd_topbar_menu)
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                text = { Text(stringResource(R.string.action_refresh)) },
                onClick = {
                    expanded = false
                    onRefresh()
                }
            )
            if (isFilterVisible != null && onToggleFilter != null) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Default.FilterList, contentDescription = null) },
                    text = { Text(stringResource(R.string.action_filter)) },
                    trailingIcon = if (isFilterVisible) {
                        { Icon(Icons.Default.Check, contentDescription = null) }
                    } else null,
                    onClick = {
                        expanded = false
                        onToggleFilter()
                    }
                )
            }
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null) },
                text = { Text(stringResource(R.string.action_sort)) },
                onClick = {
                    expanded = false
                    onOpenSort()
                }
            )
            DropdownMenuItem(
                leadingIcon = { Icon(Icons.Default.Visibility, contentDescription = null) },
                text = { Text(stringResource(R.string.action_hidden_files)) },
                trailingIcon = if (showHidden) {
                    { Icon(Icons.Default.Check, contentDescription = null) }
                } else null,
                onClick = {
                    expanded = false
                    onToggleShowHidden()
                }
            )
        }
    }
}

@Composable
fun VfsFileBrowser(
    controller: VfsBrowserController,
    openerRegistry: FileOpenerRegistry,
    thumbnailLoader: ThumbnailLoader,
    onDismiss: () -> Unit,
    onItemClick: (VfsNode) -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    storageRoots: List<DirectoryPickerRoot> = emptyList(),
    isItemEnabled: (VfsNode) -> Boolean = { true },
    topBarActions: @Composable RowScope.() -> Unit = {},
    bottomBar: @Composable () -> Unit = {}
) {
    var showGoToPathDialog by remember { mutableStateOf(false) }
    var showSortDialog by remember { mutableStateOf(false) }

    BackHandler {
        when {
            controller.isBusy -> controller.cancelLoading()
            controller.pane.canGoBack -> controller.navigateBack()
            else -> onDismiss()
        }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shadowElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .heightIn(min = 52.dp)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back)
                        )
                    }

                    StorageRootPathSelector(
                        path = controller.pane.uri.displayPath(),
                        storageRoots = storageRoots,
                        onSelectRoot = { controller.navigate(it) },
                        title = title,
                        onLongClick = { showGoToPathDialog = true },
                        modifier = Modifier.weight(1f)
                    )

                    IconButton(
                        onClick = { controller.navigateUp() },
                        enabled = controller.canNavigateUp()
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowUpward,
                            contentDescription = stringResource(R.string.action_up)
                        )
                    }

                    topBarActions()

                    VfsBrowserOverflowMenu(
                        showHidden = controller.showHidden,
                        onRefresh = { controller.refresh(showSpinner = true) },
                        onOpenSort = { showSortDialog = true },
                        onToggleShowHidden = { controller.toggleShowHidden() }
                    )
                }
            }
        },
        bottomBar = bottomBar
    ) { innerPadding ->
        FilePane(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            state = controller.pane,
            openerRegistry = openerRegistry,
            thumbnailLoader = thumbnailLoader,
            isActive = true,
            isMultiSelectMode = false,
            enableContextMenu = false,
            enableSwipeSelect = false,
            isItemEnabled = isItemEnabled,
            onActivate = {},
            onRefresh = { controller.refresh(showSpinner = true) },
            onItemClick = onItemClick,
            onItemContextMenu = {},
            onSwipeSelect = {},
            onSelectionChange = { _, _ -> },
            onHighlightConsumed = { controller.clearHighlight() },
            onScrollPositionChanged = { uri, index, offset ->
                controller.saveScrollPosition(uri, index, offset)
            }
        )
    }

    if (showGoToPathDialog) {
        GoToPathDialog(
            initialPath = controller.pane.uri.displayPath(),
            onDismiss = { showGoToPathDialog = false },
            onConfirm = { input ->
                showGoToPathDialog = false
                controller.goToPath(input)
            }
        )
    }

    if (showSortDialog) {
        SortDialog(
            current = controller.sortMode,
            onDismiss = { showSortDialog = false },
            onSelect = { mode ->
                showSortDialog = false
                controller.updateSortMode(mode)
            }
        )
    }
}