package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Shortcut
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cubewhy.freefilemanager.R
import dev.cubewhy.freefilemanager.ui.state.PaneState
import dev.cubewhy.freefilemanager.util.performTickHapticFeedback
import dev.cubewhy.freefilemanager.vfs.VfsNode
import dev.cubewhy.freefilemanager.vfs.VfsUri
import dev.cubewhy.freefilemanager.viewer.FileOpenerRegistry
import dev.cubewhy.freefilemanager.viewer.ThumbnailLoader
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

private val SlideEasing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
private val AlphaEasing = CubicBezierEasing(0.0f, 0.0f, 0.2f, 1.0f)
private const val MAX_STAGGER_ITEMS = 12
private const val STAGGER_STEP = 0.035f
private const val ITEM_ANIM_WINDOW = 0.60f

@Composable
fun FilePane(
    modifier: Modifier = Modifier,
    state: PaneState,
    openerRegistry: FileOpenerRegistry,
    thumbnailLoader: ThumbnailLoader,
    isActive: Boolean,
    isMultiSelectMode: Boolean,
    enableContextMenu: Boolean = true,
    enableSwipeSelect: Boolean = true,
    isItemEnabled: (VfsNode) -> Boolean = { true },
    isItemSwipeSelectable: (VfsNode) -> Boolean = { true },
    onActivate: () -> Unit,
    onRefresh: () -> Unit,
    onItemClick: (VfsNode) -> Unit,
    onItemContextMenu: (VfsNode) -> Unit,
    onSwipeSelect: (VfsNode) -> Unit,
    onSelectionChange: (selected: Set<VfsUri>, commitExitIfEmpty: Boolean) -> Unit,
    onHighlightConsumed: () -> Unit,
    onScrollPositionChanged: (uri: VfsUri, index: Int, offset: Int) -> Unit
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val latestIsActive by rememberUpdatedState(isActive)
    val latestOnActivate by rememberUpdatedState(onActivate)
    val latestOnScrollPositionChanged by rememberUpdatedState(onScrollPositionChanged)

    val listState = remember(state.instanceId, state.entriesUri) {
        val maxIndex = state.entries.lastIndex.coerceAtLeast(0)
        val targetIndex = state.initialScroll.index.coerceIn(0, maxIndex)
        val targetOffset =
            if (targetIndex == state.initialScroll.index) state.initialScroll.offset else 0
        LazyListState(
            firstVisibleItemIndex = targetIndex,
            firstVisibleItemScrollOffset = targetOffset
        )
    }

    // Single progress driver per directory load to avoid per-item coroutine overhead
    val entranceProgress = remember(state.instanceId, state.entriesUri) {
        Animatable(0f)
    }
    var entranceAnchorIndex by remember(state.instanceId, state.entriesUri) {
        mutableIntStateOf(listState.firstVisibleItemIndex)
    }
    val entranceSlidePx = remember(density) { with(density) { 14.dp.toPx() } }

    var wasRefreshing by remember(state.instanceId, state.entriesUri) {
        mutableStateOf(false)
    }
    var refreshAnimTrigger by remember(state.instanceId, state.entriesUri) {
        mutableIntStateOf(0)
    }

    LaunchedEffect(state.isRefreshing) {
        if (wasRefreshing && !state.isRefreshing && state.error == null) {
            refreshAnimTrigger++
        }
        wasRefreshing = state.isRefreshing
    }

    LaunchedEffect(state.instanceId, state.entriesUri, refreshAnimTrigger) {
        entranceAnchorIndex = listState.firstVisibleItemIndex
        entranceProgress.snapTo(0f)
        entranceProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = 320,
                easing = LinearEasing
            )
        )
    }

    LaunchedEffect(listState, state.entriesUri, state.isNavigating, state.isLoading) {
        if (state.isNavigating || state.isLoading) return@LaunchedEffect
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }
            .distinctUntilChanged()
            .collect { (index, offset) ->
                latestOnScrollPositionChanged(state.entriesUri, index, offset)
            }
    }

    val shouldShowLoading = state.isLoading && !state.isRefreshing
    var showLoadingUi by remember { mutableStateOf(false) }

    LaunchedEffect(shouldShowLoading) {
        if (shouldShowLoading) {
            delay(120L.milliseconds)
            showLoadingUi = true
        } else {
            showLoadingUi = false
        }
    }

    val dragSelectModifier = Modifier.rememberDragSelectModifier(
        listState = listState,
        items = state.entries,
        keySelector = { it.uri },
        isSelectable = { !it.isParentEntry && isItemSwipeSelectable(it) },
        enabled = isMultiSelectMode && isActive && !state.isNavigating,
        isMultiSelectMode = isMultiSelectMode && isActive,
        selectedKeys = state.selectedUris,
        onSelectionChange = onSelectionChange
    )

    val highlightAlpha = remember { Animatable(0f) }
    var activeHighlightUris by remember { mutableStateOf<Set<VfsUri>>(emptySet()) }

    LaunchedEffect(state.highlightRequest?.token) {
        val request = state.highlightRequest
        if (request == null || request.uris.isEmpty()) {
            activeHighlightUris = emptySet()
            highlightAlpha.snapTo(0f)
            if (request != null) onHighlightConsumed()
            return@LaunchedEffect
        }

        activeHighlightUris = request.uris
        try {
            val firstIndex = state.entries.indexOfFirst { it.uri in request.uris }
            if (firstIndex >= 0) {
                val visibleInfo = listState.layoutInfo.visibleItemsInfo
                val isVisible = visibleInfo.any { it.index == firstIndex }
                if (!isVisible) {
                    val scrollTarget = (firstIndex - 2).coerceAtLeast(0)
                    val currentFirst = visibleInfo.firstOrNull()?.index ?: 0
                    if (abs(scrollTarget - currentFirst) > 30) {
                        listState.scrollToItem(scrollTarget)
                    } else {
                        listState.animateScrollToItem(scrollTarget)
                    }
                }
            }

            highlightAlpha.snapTo(0.45f)
            delay(350L.milliseconds)
            highlightAlpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 1000)
            )
            onHighlightConsumed()
        } finally {
            activeHighlightUris = emptySet()
        }
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(
                if (isActive) MaterialTheme.colorScheme.surface
                else MaterialTheme.colorScheme.surfaceContainerLowest
            )
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial
                    )
                    if (!latestIsActive) {
                        latestOnActivate()
                    }
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
        ) {
            if (showLoadingUi) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxSize(),
                    trackColor = Color.Transparent
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            if (isActive) MaterialTheme.colorScheme.primary
                            else Color.Transparent
                        )
                )
            }
        }

        PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize()
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                Column(modifier = Modifier.fillMaxSize()) {
                    if (state.error != null && !state.isLoading) {
                        Text(
                            text = state.error,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(dragSelectModifier)
                            .pointerInput(listState) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Final)
                                        if (event.type == PointerEventType.Scroll) {
                                            val change = event.changes.firstOrNull()
                                            if (change != null && !change.isConsumed && change.scrollDelta.y != 0f) {
                                                scope.launch {
                                                    listState.scrollBy(change.scrollDelta.y * 64f)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                    ) {
                        itemsIndexed(
                            items = state.entries,
                            key = { _, node -> node.uri.toUriString() }
                        ) { index, node ->
                            val itemHighlightAlpha = if (node.uri in activeHighlightUris) {
                                highlightAlpha.value
                            } else {
                                0f
                            }

                            val itemEnabled = node.isDirectory || node.isParentEntry || isItemEnabled(node)
                            val canSwipeSelect = enableSwipeSelect &&
                                    !node.isParentEntry &&
                                    itemEnabled &&
                                    isItemSwipeSelectable(node)
                            FileRowItem(
                                modifier = Modifier
                                    .animateItem(
                                        fadeInSpec = null,
                                        fadeOutSpec = tween(durationMillis = 150),
                                        placementSpec = spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = Spring.StiffnessMediumLow
                                        )
                                    )
                                    .graphicsLayer {
                                        val progress = entranceProgress.value
                                        if (progress < 1f) {
                                            val relativeIndex = index - entranceAnchorIndex
                                            when {
                                                relativeIndex < 0 -> {
                                                    alpha = 1f
                                                    translationY = 0f
                                                }

                                                relativeIndex < MAX_STAGGER_ITEMS -> {
                                                    val start = relativeIndex * STAGGER_STEP
                                                    val rawLocal =
                                                        ((progress - start) / ITEM_ANIM_WINDOW).coerceIn(
                                                            0f,
                                                            1f
                                                        )

                                                    val slideEased = SlideEasing.transform(rawLocal)
                                                    val alphaEased = AlphaEasing.transform(rawLocal)

                                                    alpha = alphaEased
                                                    translationY =
                                                        (1f - slideEased) * entranceSlidePx
                                                }

                                                else -> {
                                                    val lastStart =
                                                        (MAX_STAGGER_ITEMS - 1) * STAGGER_STEP
                                                    val rawLocal =
                                                        ((progress - lastStart) / ITEM_ANIM_WINDOW).coerceIn(
                                                            0f,
                                                            1f
                                                        )
                                                    alpha = AlphaEasing.transform(rawLocal)
                                                    translationY =
                                                        (1f - SlideEasing.transform(rawLocal)) * entranceSlidePx
                                                }
                                            }
                                        } else {
                                            alpha = 1f
                                            translationY = 0f
                                        }
                                    },
                                node = node,
                                openerRegistry = openerRegistry,
                                isSelected = node.uri in state.selectedUris,
                                showSelectionControl = isMultiSelectMode && isActive && !node.isParentEntry,
                                thumbnailLoader = thumbnailLoader,
                                highlightAlpha = itemHighlightAlpha,
                                enabled = itemEnabled,
                                allowContextMenu = enableContextMenu && !(isMultiSelectMode && isActive) && !state.isNavigating,
                                allowSwipeSelect = canSwipeSelect,
                                onClick = { if (!state.isNavigating && itemEnabled) onItemClick(node) },
                                onContextMenu = { if (!state.isNavigating) onItemContextMenu(node) },
                                onSwipeSelect = { if (!state.isNavigating && canSwipeSelect) onSwipeSelect(node) }
                            )
                        }
                    }
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = showLoadingUi && (state.isNavigating || state.entries.isEmpty()),
                    enter = fadeIn(tween(150)),
                    exit = fadeOut(tween(150)),
                    modifier = Modifier.matchParentSize()
                ) {
                    val loadingLabel = if (state.uri.scheme == VfsUri.SCHEME_ARCHIVE) {
                        stringResource(R.string.loading_archive)
                    } else {
                        stringResource(R.string.loading_directory)
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            tonalElevation = 4.dp,
                            shadowElevation = 2.dp
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(26.dp),
                                    strokeWidth = 2.5.dp
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                Text(
                                    text = loadingLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileRowItem(
    modifier: Modifier = Modifier,
    node: VfsNode,
    openerRegistry: FileOpenerRegistry,
    isSelected: Boolean,
    showSelectionControl: Boolean,
    allowContextMenu: Boolean,
    thumbnailLoader: ThumbnailLoader,
    highlightAlpha: Float,
    onClick: () -> Unit,
    onContextMenu: () -> Unit,
    onSwipeSelect: () -> Unit,
    enabled: Boolean = true,
    allowSwipeSelect: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val maxSwipePx = with(density) { 56.dp.toPx() }
    val triggerThresholdPx = with(density) { 40.dp.toPx() }
    val swipeOffsetX = remember(node.uri) { Animatable(0f) }
    val latestOnSwipeSelect by rememberUpdatedState(onSwipeSelect)

    val baseBackground = if (isSelected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
    } else {
        Color.Transparent
    }
    val rowBackground = if (highlightAlpha > 0f) {
        MaterialTheme.colorScheme.primary.copy(alpha = highlightAlpha).compositeOver(baseBackground)
    } else {
        baseBackground
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .pointerInput(node.uri, node.isParentEntry) {
                if (node.isParentEntry || !allowSwipeSelect) return@pointerInput
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial
                    )
                    val startPos = down.position
                    var isSwipingLeft = false
                    var thresholdCrossed = false
                    var currentOffset = 0f

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (isSwipingLeft) change.consume()
                                break
                            }

                            val dx = change.position.x - startPos.x
                            val dy = change.position.y - startPos.y

                            if (!isSwipingLeft) {
                                if (abs(dy) > touchSlop || dx > touchSlop) {
                                    break
                                }
                                if (dx < -touchSlop && abs(dx) > abs(dy) * 1.5f) {
                                    isSwipingLeft = true
                                }
                            }

                            if (isSwipingLeft) {
                                change.consume()
                                val rawDrag = (dx + touchSlop).coerceAtMost(0f)
                                currentOffset = if (rawDrag >= -triggerThresholdPx) {
                                    rawDrag
                                } else {
                                    val overshoot = rawDrag + triggerThresholdPx
                                    (-triggerThresholdPx + overshoot * 0.35f).coerceAtLeast(-maxSwipePx)
                                }
                                scope.launch { swipeOffsetX.snapTo(currentOffset) }

                                val nowCrossed = currentOffset <= -triggerThresholdPx
                                if (nowCrossed && !thresholdCrossed) {
                                    thresholdCrossed = true
                                    haptic.performTickHapticFeedback()
                                } else if (!nowCrossed) {
                                    thresholdCrossed = false
                                }
                            }
                        }
                    } finally {
                        if (isSwipingLeft) {
                            val shouldToggle = currentOffset <= -triggerThresholdPx
                            scope.launch {
                                swipeOffsetX.animateTo(
                                    targetValue = 0f,
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                        stiffness = Spring.StiffnessMedium
                                    )
                                )
                            }
                            if (shouldToggle) {
                                latestOnSwipeSelect()
                            }
                        }
                    }
                }
            }
    ) {
        if (swipeOffsetX.value < -4f) {
            val progress = (-swipeOffsetX.value / triggerThresholdPx).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f * progress))
                    .padding(end = 14.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = progress),
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationX = swipeOffsetX.value; alpha = if (enabled) 1f else 0.38f }
                .background(rowBackground)
                .pointerInput(node.uri, node.isParentEntry, allowContextMenu) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.type == PointerEventType.Press &&
                                event.buttons.isSecondaryPressed &&
                                !node.isParentEntry &&
                                allowContextMenu
                            ) {
                                event.changes.forEach { it.consume() }
                                onContextMenu()
                            }
                        }
                    }
                }
                .combinedClickable(
                    enabled = enabled,
                    onClick = onClick,
                    onLongClick = if (allowContextMenu && !node.isParentEntry) {
                        { onContextMenu() }
                    } else {
                        null
                    }
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showSelectionControl) {
                Icon(
                    imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }

            Box(modifier = Modifier.size(22.dp)) {
                FileNodeIcon(
                    node = node,
                    openerRegistry = openerRegistry,
                    thumbnailLoader = thumbnailLoader,
                    size = 24.dp
                )
                if (node.isSymlink && !node.isBrokenSymlink) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .size(11.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Shortcut,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(1.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = node.name,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (node.isBrokenSymlink) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                Text(
                    text = formatMeta(node),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (node.isBrokenSymlink) {
                        MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
        }
    }
}

@Composable
private fun formatMeta(node: VfsNode): String {
    if (node.isParentEntry) return stringResource(R.string.parent_directory)
    if (node.isSymlink) {
        val target = node.symlinkTarget
        return when {
            node.isBrokenSymlink && !target.isNullOrEmpty() ->
                stringResource(R.string.meta_symlink_broken_target, target)

            node.isBrokenSymlink ->
                stringResource(R.string.meta_symlink_broken)

            !target.isNullOrEmpty() -> "→ $target"
            else -> node.permissions
        }
    }
    if (node.isDirectory) {
        return buildString {
            if (node.permissions.isNotEmpty()) append("${node.permissions} ")
            if (node.lastModified > 0L) append(formatDate(node.lastModified))
        }.trim()
    }
    val sizeText = formatSize(node.size)
    return if (node.lastModified > 0L) "$sizeText · ${formatDate(node.lastModified)}" else sizeText
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.2f MB".format(mb)
    return "%.2f GB".format(mb / 1024.0)
}

private fun formatDate(millis: Long): String {
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}