package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.cubewhy.freefilemanager.util.performTickHapticFeedback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class LazyListReorderState(
    val listState: LazyListState,
    private val scope: CoroutineScope,
    private val haptic: HapticFeedback,
    private val autoScrollEdgePx: Float,
    private val maxAutoScrollPxPerSec: Float,
    private val overdragPx: Float
) {
    var draggingKey by mutableStateOf<Any?>(null)
        private set

    var settlingKey by mutableStateOf<Any?>(null)
        private set

    val isDragging: Boolean get() = draggingKey != null

    private var desiredVisualTop by mutableFloatStateOf(0f)
    private var draggedItemHeight by mutableFloatStateOf(0f)
    private var lastKnownOffset by mutableFloatStateOf(0f)
    private var pendingLazyIndex: Int? = null
    private var autoScrollSpeed by mutableFloatStateOf(0f)

    private var sectionKeysProvider: (() -> List<Any>)? = null
    private var onSwapCallback: ((fromIndex: Int, toIndex: Int) -> Unit)? = null
    private var onDragEndCallback: (() -> Unit)? = null

    private val settlingOffset = Animatable(0f)
    private var settleJob: Job? = null

    fun isItemDragging(key: Any): Boolean = draggingKey == key

    fun translationYFor(key: Any): Float {
        if (draggingKey == key) {
            val currentOffset = findVisibleInfo(key)?.offset?.toFloat() ?: lastKnownOffset
            lastKnownOffset = currentOffset
            return desiredVisualTop - currentOffset
        }
        if (settlingKey == key) {
            return settlingOffset.value
        }
        return 0f
    }

    fun startDrag(
        key: Any,
        sectionKeys: () -> List<Any>,
        onSwap: (fromIndex: Int, toIndex: Int) -> Unit,
        onDragEnd: () -> Unit
    ): Boolean {
        val info = findVisibleInfo(key) ?: return false
        settleJob?.cancel()
        settlingKey = null

        draggingKey = key
        desiredVisualTop = info.offset.toFloat()
        lastKnownOffset = info.offset.toFloat()
        draggedItemHeight = info.size.toFloat()
        pendingLazyIndex = null
        autoScrollSpeed = 0f

        sectionKeysProvider = sectionKeys
        onSwapCallback = onSwap
        onDragEndCallback = onDragEnd

        haptic.performTickHapticFeedback()
        return true
    }

    fun onDragBy(deltaY: Float) {
        if (!isDragging) return
        desiredVisualTop = clampVisualTop(desiredVisualTop + deltaY)
        updateAutoScrollSpeed()
        checkForSwap()
    }

    fun endDrag() {
        val key = draggingKey ?: return
        val remainingOffset = translationYFor(key)
        val callback = onDragEndCallback

        draggingKey = null
        pendingLazyIndex = null
        autoScrollSpeed = 0f
        sectionKeysProvider = null
        onSwapCallback = null
        onDragEndCallback = null

        if (kotlin.math.abs(remainingOffset) > 0.5f) {
            settlingKey = key
            settleJob?.cancel()
            settleJob = scope.launch {
                settlingOffset.snapTo(remainingOffset)
                settlingOffset.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                )
                if (settlingKey == key) {
                    settlingKey = null
                }
            }
        }

        callback?.invoke()
    }

    internal suspend fun runAutoScrollLoop() {
        var lastFrameMs = withFrameMillis { it }
        while (isDragging) {
            val frameMs = withFrameMillis { it }
            val dtSec = ((frameMs - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = frameMs
            val speed = autoScrollSpeed
            if (speed != 0f) {
                val scrolled = listState.scrollBy(speed * dtSec)
                if (scrolled != 0f) {
                    desiredVisualTop = clampVisualTop(desiredVisualTop)
                    updateAutoScrollSpeed()
                    checkForSwap()
                }
            }
        }
    }

    internal fun onLayoutUpdated() {
        if (!isDragging) return
        checkForSwap()
        updateAutoScrollSpeed()
    }

    private fun findVisibleInfo(key: Any): LazyListItemInfo? {
        return listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
    }

    private fun clampVisualTop(candidateTop: Float): Float {
        val layoutInfo = listState.layoutInfo
        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat()

        var minTop = viewportStart - overdragPx
        var maxTop = (viewportEnd - draggedItemHeight + overdragPx).coerceAtLeast(minTop)

        val keys = sectionKeysProvider?.invoke().orEmpty()
        if (keys.isNotEmpty() && pendingLazyIndex == null) {
            findVisibleInfo(keys.first())?.let { firstInfo ->
                minTop = maxOf(minTop, firstInfo.offset.toFloat() - overdragPx)
            }
            findVisibleInfo(keys.last())?.let { lastInfo ->
                val sectionMaxTop = lastInfo.offset + lastInfo.size - draggedItemHeight + overdragPx
                maxTop = minOf(maxTop, sectionMaxTop)
            }
        }

        return if (minTop <= maxTop) {
            candidateTop.coerceIn(minTop, maxTop)
        } else {
            minTop
        }
    }

    private fun updateAutoScrollSpeed() {
        val key = draggingKey ?: run {
            autoScrollSpeed = 0f
            return
        }
        val layoutInfo = listState.layoutInfo
        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
        val keys = sectionKeysProvider?.invoke().orEmpty()
        val currentIdx = keys.indexOf(key)

        val visualTop = desiredVisualTop
        val visualBottom = desiredVisualTop + draggedItemHeight

        val firstInfo = keys.firstOrNull()?.let { findVisibleInfo(it) }
        val lastInfo = keys.lastOrNull()?.let { findVisibleInfo(it) }

        val canMoveUpInSection = currentIdx > 0 ||
                (firstInfo == null || firstInfo.offset < viewportStart)
        val canMoveDownInSection = (currentIdx in 0 until keys.lastIndex) ||
                (lastInfo == null || lastInfo.offset + lastInfo.size > viewportEnd)

        autoScrollSpeed = when {
            visualTop < viewportStart + autoScrollEdgePx &&
                    canMoveUpInSection &&
                    listState.canScrollBackward -> {
                val factor = ((viewportStart + autoScrollEdgePx - visualTop) / autoScrollEdgePx)
                    .coerceIn(0f, 1.5f)
                -maxAutoScrollPxPerSec * factor
            }

            visualBottom > viewportEnd - autoScrollEdgePx &&
                    canMoveDownInSection &&
                    listState.canScrollForward -> {
                val factor = ((visualBottom - (viewportEnd - autoScrollEdgePx)) / autoScrollEdgePx)
                    .coerceIn(0f, 1.5f)
                maxAutoScrollPxPerSec * factor
            }

            else -> 0f
        }
    }

    private fun checkForSwap() {
        val key = draggingKey ?: return
        val keys = sectionKeysProvider?.invoke() ?: return
        val onSwap = onSwapCallback ?: return
        val currentInfo = findVisibleInfo(key) ?: return

        val pending = pendingLazyIndex
        if (pending != null) {
            if (currentInfo.index != pending) return
            pendingLazyIndex = null
        }

        val currentSectionIdx = keys.indexOf(key)
        if (currentSectionIdx < 0) return

        draggedItemHeight = currentInfo.size.toFloat()
        lastKnownOffset = currentInfo.offset.toFloat()

        val visualTop = desiredVisualTop
        val visualBottom = desiredVisualTop + currentInfo.size

        if (currentSectionIdx < keys.lastIndex) {
            val nextInfo = findVisibleInfo(keys[currentSectionIdx + 1])
            if (nextInfo != null && visualBottom > nextInfo.offset + nextInfo.size * 0.55f) {
                performSwap(
                    fromSectionIdx = currentSectionIdx,
                    toSectionIdx = currentSectionIdx + 1,
                    currentInfo = currentInfo,
                    targetInfo = nextInfo,
                    onSwap = onSwap
                )
                return
            }
        }

        if (currentSectionIdx > 0) {
            val prevInfo = findVisibleInfo(keys[currentSectionIdx - 1])
            if (prevInfo != null && visualTop < prevInfo.offset + prevInfo.size * 0.45f) {
                performSwap(
                    fromSectionIdx = currentSectionIdx,
                    toSectionIdx = currentSectionIdx - 1,
                    currentInfo = currentInfo,
                    targetInfo = prevInfo,
                    onSwap = onSwap
                )
            }
        }
    }

    private fun performSwap(
        fromSectionIdx: Int,
        toSectionIdx: Int,
        currentInfo: LazyListItemInfo,
        targetInfo: LazyListItemInfo,
        onSwap: (Int, Int) -> Unit
    ) {
        val firstIdx = listState.firstVisibleItemIndex
        val firstOffset = listState.firstVisibleItemScrollOffset
        val involvesFirstVisible = currentInfo.index == firstIdx || targetInfo.index == firstIdx

        pendingLazyIndex = targetInfo.index
        onSwap(fromSectionIdx, toSectionIdx)

        if (involvesFirstVisible) {
            listState.requestScrollToItem(firstIdx, firstOffset)
        }
        haptic.performTickHapticFeedback()
    }
}

@Composable
fun rememberLazyListReorderState(
    listState: LazyListState,
    autoScrollEdge: Dp = 56.dp,
    maxAutoScrollSpeed: Dp = 460.dp,
    overdrag: Dp = 12.dp
): LazyListReorderState {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val autoScrollEdgePx = with(density) { autoScrollEdge.toPx() }
    val maxAutoScrollPxPerSec = with(density) { maxAutoScrollSpeed.toPx() }
    val overdragPx = with(density) { overdrag.toPx() }

    val state = remember(listState, autoScrollEdgePx, maxAutoScrollPxPerSec, overdragPx) {
        LazyListReorderState(
            listState = listState,
            scope = scope,
            haptic = haptic,
            autoScrollEdgePx = autoScrollEdgePx,
            maxAutoScrollPxPerSec = maxAutoScrollPxPerSec,
            overdragPx = overdragPx
        )
    }

    LaunchedEffect(state, state.isDragging) {
        if (state.isDragging) {
            state.runAutoScrollLoop()
        }
    }

    LaunchedEffect(state, state.isDragging) {
        if (!state.isDragging) return@LaunchedEffect
        snapshotFlow { state.listState.layoutInfo.visibleItemsInfo.map { it.key to it.offset } }
            .collect { state.onLayoutUpdated() }
    }

    return state
}

fun Modifier.reorderableItemVisual(
    state: LazyListReorderState,
    key: Any
): Modifier {
    val isElevated = state.draggingKey == key || state.settlingKey == key
    return this
        .zIndex(if (isElevated) 1f else 0f)
        .graphicsLayer {
            translationY = state.translationYFor(key)
        }
}

fun Modifier.reorderableDragHandle(
    state: LazyListReorderState,
    itemKey: Any,
    enabled: Boolean,
    sectionKeys: () -> List<Any>,
    onSwap: (fromIndex: Int, toIndex: Int) -> Unit,
    onDragEnd: () -> Unit
): Modifier = composed {
    if (!enabled) return@composed this

    val latestSectionKeys by rememberUpdatedState(sectionKeys)
    val latestOnSwap by rememberUpdatedState(onSwap)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)
    var handleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    this
        .onGloballyPositioned { handleCoords = it }
        .pointerInput(state, itemKey, enabled) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val startCoords = handleCoords ?: return@awaitEachGesture
                if (!startCoords.isAttached) return@awaitEachGesture

                val started = state.startDrag(
                    key = itemKey,
                    sectionKeys = { latestSectionKeys() },
                    onSwap = { from, to -> latestOnSwap(from, to) },
                    onDragEnd = { latestOnDragEnd() }
                )
                if (!started) return@awaitEachGesture

                down.consume()
                var lastRootY = startCoords.localToRoot(down.position).y

                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        val currentCoords = handleCoords
                        if (currentCoords != null && currentCoords.isAttached) {
                            val rootY = currentCoords.localToRoot(change.position).y
                            val deltaY = rootY - lastRootY
                            lastRootY = rootY
                            if (deltaY != 0f) {
                                state.onDragBy(deltaY)
                            }
                        }
                        change.consume()
                    }
                } finally {
                    state.endDrag()
                }
            }
        }
}