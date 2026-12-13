package dev.cubewhy.freefilemanager.ui.screen

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.task.ActiveTaskState
import dev.cubewhy.freefilemanager.ui.state.FileDialogState
import dev.cubewhy.freefilemanager.ui.state.FileManagerViewModel
import dev.cubewhy.freefilemanager.util.ByteSizeFormatter
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalLocale

@Composable
internal fun FileManagerTopBar(
    viewModel: FileManagerViewModel,
    onOpenDrawer: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val activeTask by viewModel.taskState.collectAsState()
    val activePaneState = uiState.activePaneState
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var topMenuExpanded by remember { mutableStateOf(false) }
    val filterFocusRequester = remember { FocusRequester() }
    val pathScrollState = rememberScrollState()
    val statsScrollState = rememberScrollState()

    LaunchedEffect(uiState.isFilterVisible) {
        if (uiState.isFilterVisible) {
            runCatching { filterFocusRequester.requestFocus() }
        }
    }

    val openGoToPathDialog = {
        viewModel.openDialog(
            FileDialogState.GoToPath(
                pane = uiState.activePane,
                initialPath = activePaneState.uri.displayPath()
            )
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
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
                if (uiState.isMultiSelectMode) {
                    IconButton(onClick = { viewModel.exitMultiSelect() }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.action_cancel)
                        )
                    }
                    AnimatedSelectedCountText(
                        count = activePaneState.selectedUris.size,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(
                            Icons.Default.Menu,
                            contentDescription = stringResource(R.string.cd_open_drawer)
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .animateContentSize(
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                            .combinedClickable(
                                onClick = openGoToPathDialog,
                                onLongClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val cm =
                                        context.getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(
                                        ClipData.newPlainText(
                                            "path",
                                            activePaneState.uri.displayPath()
                                        )
                                    )
                                    viewModel.emitStringMessage(R.string.msg_path_copied)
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
                            }
                    ) {
                        val currentPath = activePaneState.uri.displayPath()
                        AnimatedPathText(currentPath)

                        val statsText = activePaneState.diskUsage?.let { disk ->
                            stringResource(
                                R.string.topbar_stats_with_disk,
                                activePaneState.folderCount,
                                activePaneState.fileCount,
                                ByteSizeFormatter.format(disk.usedBytes),
                                ByteSizeFormatter.format(disk.totalBytes),
                                disk.usedPercent
                            )
                        } ?: stringResource(
                            R.string.topbar_stats_no_disk,
                            activePaneState.folderCount,
                            activePaneState.fileCount
                        )
                        AnimatedContent(
                            targetState = statsText,
                            transitionSpec = {
                                fadeIn(animationSpec = tween(durationMillis = 160)) togetherWith
                                        fadeOut(animationSpec = tween(durationMillis = 120))
                            },
                            label = "cwd_stats_fade"
                        ) { animatedStats ->
                            Row(
                                modifier = Modifier.horizontalScroll(statsScrollState),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = animatedStats,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }

                Box {
                    IconButton(onClick = { topMenuExpanded = true }) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.cd_topbar_menu)
                        )
                    }
                    DropdownMenu(
                        expanded = topMenuExpanded,
                        onDismissRequest = { topMenuExpanded = false }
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
                                topMenuExpanded = false
                                viewModel.refreshAll(showSpinner = true)
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = null
                                )
                            },
                            text = { Text(stringResource(R.string.action_search)) },
                            onClick = {
                                topMenuExpanded = false
                                viewModel.openSearch()
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Default.SelectAll,
                                    contentDescription = null
                                )
                            },
                            text = { Text(stringResource(R.string.action_select_all)) },
                            onClick = {
                                topMenuExpanded = false
                                viewModel.selectAllAndEnterMultiSelect()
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
                                topMenuExpanded = false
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
                                topMenuExpanded = false
                                viewModel.openDialog(FileDialogState.Sort)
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
                                topMenuExpanded = false
                                viewModel.toggleShowHidden()
                            }
                        )
                        if (viewModel.vfsManager.supportsSymlinks(activePaneState.uri)) {
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Link,
                                        contentDescription = null
                                    )
                                },
                                text = { Text(stringResource(R.string.action_create_symlink)) },
                                onClick = {
                                    topMenuExpanded = false
                                    viewModel.openDialog(
                                        FileDialogState.CreateSymlink(
                                            pane = uiState.activePane
                                        )
                                    )
                                }
                            )
                        }
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Default.BookmarkAdd,
                                    contentDescription = null
                                )
                            },
                            text = { Text(stringResource(R.string.action_add_bookmark)) },
                            onClick = {
                                topMenuExpanded = false
                                viewModel.bookmarkCurrentDirectory()
                            }
                        )
                        if (activePaneState.uri.scheme == VfsUri.SCHEME_ARCHIVE) {
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Unarchive,
                                        contentDescription = null
                                    )
                                },
                                text = { Text(stringResource(R.string.action_extract_archive)) },
                                onClick = {
                                    topMenuExpanded = false
                                    viewModel.openExtractArchiveDialog(uiState.activePane)
                                }
                            )
                        }
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Home,
                                    contentDescription = null
                                )
                            },
                            text = { Text(stringResource(R.string.action_set_home)) },
                            onClick = {
                                topMenuExpanded = false
                                viewModel.setCurrentAsHome()
                            }
                        )
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    Icons.Default.SwapHoriz,
                                    contentDescription = null
                                )
                            },
                            text = { Text(stringResource(R.string.action_swap_windows)) },
                            onClick = {
                                topMenuExpanded = false
                                viewModel.swapPanes()
                            }
                        )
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

        val hiddenTask = activeTask?.takeIf { it.isHidden }
        if (hiddenTask != null) {
            BackgroundTaskBanner(
                task = hiddenTask,
                onExpand = { viewModel.showTaskDialog() },
                onCancel = { viewModel.cancelCurrentTask() }
            )
        }
    }
}

@Composable
private fun BackgroundTaskBanner(
    task: ActiveTaskState,
    onExpand: () -> Unit,
    onCancel: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onExpand)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (task.isIndeterminate) {
                        "${task.title}: ${task.currentItem}"
                    } else {
                        "${task.title} (${task.progressPercent}%): ${task.currentItem}"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                IconButton(onClick = onCancel, modifier = Modifier.size(24.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.action_cancel),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            if (task.isIndeterminate) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            } else {
                LinearProgressIndicator(
                    progress = { task.progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                )
            }
        }
    }
}

@Composable
internal fun AnimatedPathText(
    path: String,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
) {
    val pathDiffHolder = remember { PathDiffHolder(path) }
    val pathDiff = pathDiffHolder.update(path)

    LaunchedEffect(path) {
        withFrameNanos { }
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    Row(
        modifier = modifier.horizontalScroll(scrollState),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (pathDiff.commonPrefix.isNotEmpty()) {
            Text(
                text = pathDiff.commonPrefix,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        }
        AnimatedContent(
            targetState = pathDiff,
            contentKey = { it.fullPath },
            transitionSpec = {
                (fadeIn(animationSpec = tween(durationMillis = 180)) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 140)))
                    .using(null)
            },
            label = "cwd_diff_fade"
        ) { slotState ->
            val segmentText = if (slotState.fullPath == pathDiff.fullPath) {
                pathDiff.newSuffix
            } else {
                pathDiff.oldSuffix
            }
            Text(
                text = segmentText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

private data class PathDiffState(
    val fullPath: String,
    val commonPrefix: String,
    val oldSuffix: String,
    val newSuffix: String
)

private class PathDiffHolder(initialPath: String) {
    private var state = PathDiffState(
        fullPath = initialPath,
        commonPrefix = initialPath,
        oldSuffix = "",
        newSuffix = ""
    )

    fun update(newPath: String): PathDiffState {
        val prevPath = state.fullPath
        if (prevPath != newPath) {
            val (prefix, oldSuffix, newSuffix) = splitPathCommonPrefix(prevPath, newPath)
            state = PathDiffState(
                fullPath = newPath,
                commonPrefix = prefix,
                oldSuffix = oldSuffix,
                newSuffix = newSuffix
            )
        }
        return state
    }
}

private fun splitPathCommonPrefix(oldPath: String, newPath: String): Triple<String, String, String> {
    if (oldPath == newPath) {
        return Triple(newPath, "", "")
    }
    val minLen = minOf(oldPath.length, newPath.length)
    var i = 0
    while (i < minLen && oldPath[i] == newPath[i]) {
        i++
    }
    if (i == oldPath.length && (oldPath.endsWith('/') || newPath[i] == '/' || newPath[i] == '!')) {
        return Triple(oldPath, "", newPath.substring(i))
    }
    if (i == newPath.length && (newPath.endsWith('/') || oldPath[i] == '/' || oldPath[i] == '!')) {
        return Triple(newPath, oldPath.substring(i), "")
    }
    val commonRaw = oldPath.substring(0, i)
    val lastSep = maxOf(commonRaw.lastIndexOf('/'), commonRaw.lastIndexOf('!'))
    val splitIndex = if (lastSep >= 0) lastSep + 1 else 0
    return Triple(
        oldPath.substring(0, splitIndex),
        oldPath.substring(splitIndex),
        newPath.substring(splitIndex)
    )
}

private const val COUNT_PLACEHOLDER = 987

@Composable
internal fun AnimatedSelectedCountText(
    count: Int,
    modifier: Modifier = Modifier
) {
    val locale = LocalLocale.current.platformLocale
    val placeholderToken = remember(locale) {
        String.format(locale, "%d", COUNT_PLACEHOLDER)
    }
    val template = stringResource(R.string.msg_selected_count, COUNT_PLACEHOLDER)
    val parts = remember(template, placeholderToken) {
        template.split(placeholderToken, limit = 2)
    }
    val textStyle = MaterialTheme.typography.titleSmall

    if (parts.size == 2) {
        Row(
            modifier = modifier,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (parts[0].isNotEmpty()) {
                Text(text = parts[0], style = textStyle, maxLines = 1)
            }
            AnimatedContent(
                targetState = count,
                transitionSpec = {
                    val rollingSpec = if (targetState > initialState) {
                        (slideInVertically(animationSpec = tween(180)) { it } +
                                fadeIn(animationSpec = tween(150))) togetherWith
                                (slideOutVertically(animationSpec = tween(180)) { -it } +
                                        fadeOut(animationSpec = tween(120)))
                    } else {
                        (slideInVertically(animationSpec = tween(180)) { -it } +
                                fadeIn(animationSpec = tween(150))) togetherWith
                                (slideOutVertically(animationSpec = tween(180)) { it } +
                                        fadeOut(animationSpec = tween(120)))
                    }
                    rollingSpec.using(SizeTransform(clip = true))
                },
                label = "selected_count_roll"
            ) { animatedCount ->
                Text(
                    text = String.format(locale, "%d", animatedCount),
                    style = textStyle,
                    maxLines = 1
                )
            }
            if (parts[1].isNotEmpty()) {
                Text(
                    text = parts[1],
                    style = textStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        Text(
            text = stringResource(R.string.msg_selected_count, count),
            style = textStyle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier
        )
    }
}