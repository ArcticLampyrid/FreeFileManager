package dev.cubewhy.freefilemanager.ui.components

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.vfs.Bookmark
import dev.cubewhy.freefilemanager.vfs.VfsUri
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

enum class QuickSheetTab { HISTORY, BOOKMARKS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryBookmarksBottomSheet(
    offsetY: Animatable<Float, AnimationVector1D>,
    sheetHeightPx: Float,
    flingVelocityPx: Float,
    onSheetHeightChanged: (Float) -> Unit,
    onDragStateChanged: (Boolean) -> Unit,
    initialTab: QuickSheetTab,
    preselectedBookmarkUri: VfsUri?,
    history: List<VfsUri>,
    bookmarks: List<Bookmark>,
    onTabChanged: (QuickSheetTab) -> Unit,
    onDismiss: () -> Unit,
    onNavigateHistory: (VfsUri) -> Unit,
    onRemoveHistoryItem: (VfsUri) -> Unit,
    onClearHistory: () -> Unit,
    onOpenBookmark: (Bookmark) -> Unit,
    onDeleteBookmarks: (Set<VfsUri>) -> Unit,
    onReorderBookmarks: (List<Bookmark>) -> Unit
) {
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = initialTab.ordinal,
        pageCount = { QuickSheetTab.entries.size }
    )
    var isBookmarkSelectMode by remember(preselectedBookmarkUri) {
        mutableStateOf(preselectedBookmarkUri != null)
    }
    var selectedBookmarks by remember(preselectedBookmarkUri) {
        mutableStateOf(preselectedBookmarkUri?.let { setOf(it) } ?: emptySet())
    }
    var isReorderingBookmarks by remember { mutableStateOf(false) }

    LaunchedEffect(initialTab) {
        if (pagerState.currentPage != initialTab.ordinal) {
            pagerState.scrollToPage(initialTab.ordinal)
        }
    }

    LaunchedEffect(pagerState.settledPage) {
        val tab = QuickSheetTab.entries[pagerState.settledPage]
        if (tab == QuickSheetTab.HISTORY) {
            isBookmarkSelectMode = false
            selectedBookmarks = emptySet()
            isReorderingBookmarks = false
        }
        onTabChanged(tab)
    }

    PredictiveBackHandler(
        enabled = pagerState.currentPage == QuickSheetTab.BOOKMARKS.ordinal && isBookmarkSelectMode
    ) { events ->
        try {
            events.collect {}
            isBookmarkSelectMode = false
            selectedBookmarks = emptySet()
        } catch (_: CancellationException) {
        }
    }

    val settleSheet: (Float) -> Unit = { velocityY ->
        onDragStateChanged(false)
        val shouldDismiss = velocityY > flingVelocityPx ||
                (velocityY >= -flingVelocityPx && offsetY.value > sheetHeightPx * 0.28f)
        if (shouldDismiss) {
            onDismiss()
        } else {
            scope.launch {
                offsetY.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
            }
        }
    }

    val nestedScrollConnection = remember(sheetHeightPx, flingVelocityPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (isReorderingBookmarks) return Offset.Zero
                if (source == NestedScrollSource.UserInput && available.y < 0f && offsetY.value > 0f) {
                    val next = (offsetY.value + available.y).coerceIn(0f, sheetHeightPx)
                    val consumed = next - offsetY.value
                    scope.launch { offsetY.snapTo(next) }
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (isReorderingBookmarks) return Offset.Zero
                if (source == NestedScrollSource.UserInput && available.y > 0f) {
                    onDragStateChanged(true)
                    val next = (offsetY.value + available.y).coerceIn(0f, sheetHeightPx)
                    val deltaConsumed = next - offsetY.value
                    scope.launch { offsetY.snapTo(next) }
                    return Offset(0f, deltaConsumed)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (isReorderingBookmarks) return Velocity.Zero
                if (offsetY.value > 0f) {
                    settleSheet(available.y)
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (isReorderingBookmarks) return Velocity.Zero
                if (offsetY.value > 0f) {
                    settleSheet(available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val progress = if (sheetHeightPx > 0f) {
                        (1f - offsetY.value / sheetHeightPx).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    alpha = progress * 0.32f
                }
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
        )

        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { onSheetHeightChanged(it.height.toFloat()) }
                .graphicsLayer {
                    translationY = offsetY.value
                }
                .nestedScroll(nestedScrollConnection),
            shape = BottomSheetDefaults.ExpandedShape,
            color = BottomSheetDefaults.ContainerColor,
            tonalElevation = BottomSheetDefaults.Elevation
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .heightIn(min = 320.dp, max = 520.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .draggable(
                            orientation = Orientation.Vertical,
                            state = rememberDraggableState { delta ->
                                scope.launch {
                                    val next = (offsetY.value + delta).coerceIn(0f, sheetHeightPx)
                                    offsetY.snapTo(next)
                                }
                            },
                            onDragStarted = { onDragStateChanged(true) },
                            onDragStopped = { velocity -> settleSheet(velocity) }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    BottomSheetDefaults.DragHandle()
                }

                PrimaryTabRow(
                    selectedTabIndex = pagerState.currentPage,
                    containerColor = BottomSheetDefaults.ContainerColor
                ) {
                    Tab(
                        selected = pagerState.currentPage == QuickSheetTab.HISTORY.ordinal,
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(QuickSheetTab.HISTORY.ordinal)
                            }
                        },
                        text = { Text(stringResource(R.string.sheet_tab_history)) }
                    )
                    Tab(
                        selected = pagerState.currentPage == QuickSheetTab.BOOKMARKS.ordinal,
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(QuickSheetTab.BOOKMARKS.ordinal)
                            }
                        },
                        text = { Text(stringResource(R.string.sheet_tab_bookmarks)) }
                    )
                }

                HorizontalPager(
                    state = pagerState,
                    userScrollEnabled = !isReorderingBookmarks,
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier.fillMaxWidth()
                ) { page ->
                    if (page == QuickSheetTab.HISTORY.ordinal) {
                        HistoryTabContent(
                            history = history,
                            onNavigate = {
                                onDismiss()
                                onNavigateHistory(it)
                            },
                            onRemoveItem = onRemoveHistoryItem,
                            onClearAll = onClearHistory
                        )
                    } else {
                        BookmarksTabContent(
                            bookmarks = bookmarks,
                            isMultiSelectMode = isBookmarkSelectMode,
                            selectedUris = selectedBookmarks,
                            onEnterMultiSelect = { initial ->
                                isBookmarkSelectMode = true
                                selectedBookmarks = initial
                            },
                            onExitMultiSelect = {
                                isBookmarkSelectMode = false
                                selectedBookmarks = emptySet()
                            },
                            onSelectionChange = { next, commitExitIfEmpty ->
                                selectedBookmarks = next
                                if (commitExitIfEmpty && next.isEmpty()) {
                                    isBookmarkSelectMode = false
                                }
                            },
                            onOpenBookmark = {
                                onDismiss()
                                onOpenBookmark(it)
                            },
                            onDeleteSelected = { uris ->
                                onDeleteBookmarks(uris)
                                isBookmarkSelectMode = false
                                selectedBookmarks = emptySet()
                            },
                            onReorderBookmarks = onReorderBookmarks,
                            onReorderingStateChanged = { isReorderingBookmarks = it }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryTabContent(
    history: List<VfsUri>,
    onNavigate: (VfsUri) -> Unit,
    onRemoveItem: (VfsUri) -> Unit,
    onClearAll: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (history.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onClearAll) {
                    Icon(
                        Icons.Default.DeleteSweep,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.action_clear_history), fontSize = 12.sp)
                }
            }
            HorizontalDivider()
        }

        if (history.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.sheet_empty_history),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(history, key = { it.toUriString() }) { uri ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onNavigate(uri) }
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = uri.displayPath(),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { onRemoveItem(uri) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = stringResource(R.string.action_delete),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BookmarksTabContent(
    bookmarks: List<Bookmark>,
    isMultiSelectMode: Boolean,
    selectedUris: Set<VfsUri>,
    onEnterMultiSelect: (Set<VfsUri>) -> Unit,
    onExitMultiSelect: () -> Unit,
    onSelectionChange: (selected: Set<VfsUri>, commitExitIfEmpty: Boolean) -> Unit,
    onOpenBookmark: (Bookmark) -> Unit,
    onDeleteSelected: (Set<VfsUri>) -> Unit,
    onReorderBookmarks: (List<Bookmark>) -> Unit,
    onReorderingStateChanged: (Boolean) -> Unit
) {
    val listState = rememberLazyListState()
    val reorderState = rememberLazyListReorderState(listState = listState)

    var localBookmarks by remember { mutableStateOf(bookmarks) }
    LaunchedEffect(bookmarks, reorderState.isDragging) {
        if (!reorderState.isDragging) {
            localBookmarks = bookmarks
        }
    }
    LaunchedEffect(reorderState.isDragging) {
        onReorderingStateChanged(reorderState.isDragging)
    }

    val showDragHandles = isMultiSelectMode && localBookmarks.size > 1

    val dragSelectModifier = Modifier.rememberDragSelectModifier(
        listState = listState,
        items = localBookmarks,
        keySelector = { it.uri },
        enabled = localBookmarks.isNotEmpty() && !reorderState.isDragging,
        isMultiSelectMode = isMultiSelectMode,
        selectedKeys = selectedUris,
        onEnterMultiSelect = { onEnterMultiSelect(emptySet()) },
        onSelectionChange = onSelectionChange,
        trailingExcludeWidth = if (showDragHandles) 56.dp else 0.dp,
        autoScrollEdge = 48.dp,
        maxAutoScrollSpeed = 480.dp
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        if (localBookmarks.isNotEmpty() && isMultiSelectMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onExitMultiSelect) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.action_cancel)
                    )
                }
                Text(
                    text = stringResource(R.string.msg_selected_count, selectedUris.size),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = {
                        val all = localBookmarks.map { it.uri }.toSet()
                        val next = if (selectedUris.size == all.size) emptySet() else all
                        onSelectionChange(next, true)
                    }
                ) {
                    Icon(
                        Icons.Default.SelectAll,
                        contentDescription = stringResource(R.string.action_select_all)
                    )
                }
                IconButton(
                    onClick = { onDeleteSelected(selectedUris) },
                    enabled = selectedUris.isNotEmpty()
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.action_delete),
                        tint = if (selectedUris.isNotEmpty()) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
            HorizontalDivider()
        }

        if (localBookmarks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.sheet_empty_bookmarks),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(dragSelectModifier)
            ) {
                items(localBookmarks, key = { it.uri.toUriString() }) { bookmark ->
                    val itemKey = bookmark.uri.toUriString()
                    val isSelected = bookmark.uri in selectedUris
                    val isDraggingThis = reorderState.isItemDragging(itemKey)

                    Surface(
                        color = when {
                            isDraggingThis -> MaterialTheme.colorScheme.surfaceContainerHigh
                            isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                            else -> Color.Transparent
                        },
                        shadowElevation = if (isDraggingThis) 6.dp else 0.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = null,
                                fadeOutSpec = null,
                                placementSpec = if (isDraggingThis) null else spring(
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                            .reorderableItemVisual(reorderState, itemKey)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = {
                                        if (reorderState.isDragging) return@combinedClickable
                                        if (isMultiSelectMode) {
                                            val next = if (isSelected) {
                                                selectedUris - bookmark.uri
                                            } else {
                                                selectedUris + bookmark.uri
                                            }
                                            onSelectionChange(next, true)
                                        } else {
                                            onOpenBookmark(bookmark)
                                        }
                                    }
                                )
                                .padding(
                                    start = 16.dp,
                                    end = if (showDragHandles) 8.dp else 16.dp,
                                    top = 10.dp,
                                    bottom = 10.dp
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (isMultiSelectMode) {
                                Icon(
                                    imageVector = if (isSelected) {
                                        Icons.Default.CheckCircle
                                    } else {
                                        Icons.Outlined.RadioButtonUnchecked
                                    },
                                    contentDescription = null,
                                    tint = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outline
                                    },
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                            }
                            Icon(
                                imageVector = if (bookmark.isDirectory) {
                                    Icons.Default.Folder
                                } else {
                                    Icons.AutoMirrored.Filled.InsertDriveFile
                                },
                                contentDescription = null,
                                tint = if (bookmark.isDirectory) {
                                    Color(0xFFFFB300)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = bookmark.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = bookmark.uri.displayPath(),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (showDragHandles) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .reorderableDragHandle(
                                            state = reorderState,
                                            itemKey = itemKey,
                                            enabled = true,
                                            sectionKeys = { localBookmarks.map { it.uri.toUriString() } },
                                            onSwap = { from, to ->
                                                localBookmarks =
                                                    localBookmarks.toMutableList().apply {
                                                        add(to, removeAt(from))
                                                    }
                                            },
                                            onDragEnd = {
                                                onReorderBookmarks(localBookmarks)
                                            }
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DragHandle,
                                        contentDescription = stringResource(R.string.cd_drag_to_reorder),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}