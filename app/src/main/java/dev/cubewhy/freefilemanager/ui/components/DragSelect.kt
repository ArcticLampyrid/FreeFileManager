package dev.cubewhy.freefilemanager.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.cubewhy.freefilemanager.util.performTickHapticFeedback
import kotlin.math.abs

private class DragSelectSession<K> {
    var isActive by mutableStateOf(false)
    var autoScrollSpeed by mutableFloatStateOf(0f)
    var pointerY: Float = 0f
    var anchorIndex: Int = -1
    var lastIndex: Int = -1
    var targetSelected: Boolean = true
    var initialSelection: Set<K> = emptySet()
    var currentSelection: Set<K> = emptySet()

    fun begin(
        startIndex: Int?,
        anchorKey: K?,
        selected: Set<K>,
        pointerY: Float
    ) {
        this.initialSelection = selected
        this.currentSelection = selected
        this.pointerY = pointerY
        this.lastIndex = -1
        if (startIndex != null && anchorKey != null) {
            this.anchorIndex = startIndex
            this.targetSelected = anchorKey !in selected
        } else {
            this.anchorIndex = -1
            this.targetSelected = true
        }
        this.isActive = true
    }

    fun reset(): Set<K> {
        val result = currentSelection
        isActive = false
        autoScrollSpeed = 0f
        anchorIndex = -1
        lastIndex = -1
        initialSelection = emptySet()
        currentSelection = emptySet()
        return result
    }
}

@Composable
fun <T, K> Modifier.rememberDragSelectModifier(
    listState: LazyListState,
    items: List<T>,
    keySelector: (T) -> K,
    isSelectable: (T) -> Boolean = { true },
    enabled: Boolean,
    isMultiSelectMode: Boolean,
    selectedKeys: Set<K>,
    onEnterMultiSelect: () -> Unit = {},
    onSelectionChange: (selected: Set<K>, commitExitIfEmpty: Boolean) -> Unit,
    hotzoneWidth: Dp = 64.dp,
    trailingExcludeWidth: Dp = 0.dp,
    autoScrollEdge: Dp = 56.dp,
    maxAutoScrollSpeed: Dp = 520.dp
): Modifier {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current

    val hotzonePx = with(density) { hotzoneWidth.toPx() }
    val trailingExcludePx = with(density) { trailingExcludeWidth.toPx() }
    val autoScrollEdgePx = with(density) { autoScrollEdge.toPx() }
    val maxAutoScrollPxPerSec = with(density) { maxAutoScrollSpeed.toPx() }

    val session = remember { DragSelectSession<K>() }
    val latestEnabled by rememberUpdatedState(enabled)
    val latestItems by rememberUpdatedState(items)
    val latestKeySelector by rememberUpdatedState(keySelector)
    val latestIsSelectable by rememberUpdatedState(isSelectable)
    val latestIsMultiSelect by rememberUpdatedState(isMultiSelectMode)
    val latestSelected by rememberUpdatedState(selectedKeys)
    val latestOnEnterMultiSelect by rememberUpdatedState(onEnterMultiSelect)
    val latestOnSelectionChange by rememberUpdatedState(onSelectionChange)
    val latestTrailingExcludePx by rememberUpdatedState(trailingExcludePx)

    fun itemIndexAtY(y: Float): Int? {
        val info = listState.layoutInfo
        val visible = info.visibleItemsInfo
        if (visible.isEmpty()) return null
        val adjustedY = y + info.viewportStartOffset
        visible.firstOrNull { adjustedY >= it.offset && adjustedY < it.offset + it.size }
            ?.let { return it.index }
        return if (adjustedY < visible.first().offset) visible.first().index else visible.last().index
    }

    fun applyRangeAt(y: Float) {
        val currentItems = latestItems
        if (currentItems.isEmpty()) return
        val currentIdx = itemIndexAtY(y) ?: return
        if (session.anchorIndex < 0) {
            val anchorItem = currentItems.getOrNull(currentIdx) ?: return
            if (!latestIsSelectable(anchorItem)) return
            session.anchorIndex = currentIdx
            session.targetSelected = latestKeySelector(anchorItem) !in session.initialSelection
        }
        if (currentIdx == session.lastIndex) return
        session.lastIndex = currentIdx
        haptic.performTickHapticFeedback()

        val start = minOf(session.anchorIndex, currentIdx).coerceIn(0, currentItems.lastIndex)
        val end = maxOf(session.anchorIndex, currentIdx).coerceIn(0, currentItems.lastIndex)
        val rangeKeys = (start..end)
            .map { currentItems[it] }
            .filter { latestIsSelectable(it) }
            .map { latestKeySelector(it) }
            .toSet()

        val nextSelection = if (session.targetSelected) {
            session.initialSelection + rangeKeys
        } else {
            session.initialSelection - rangeKeys
        }
        session.currentSelection = nextSelection
        latestOnSelectionChange(nextSelection, false)
    }

    fun computeAutoScrollSpeed(y: Float): Float {
        val height = listState.layoutInfo.viewportSize.height.toFloat()
        if (height <= 0f) return 0f
        return when {
            y < autoScrollEdgePx -> {
                val factor = ((autoScrollEdgePx - y) / autoScrollEdgePx).coerceIn(0f, 1.5f)
                -maxAutoScrollPxPerSec * factor
            }
            y > height - autoScrollEdgePx -> {
                val factor = ((y - (height - autoScrollEdgePx)) / autoScrollEdgePx).coerceIn(0f, 1.5f)
                maxAutoScrollPxPerSec * factor
            }
            else -> 0f
        }
    }

    LaunchedEffect(session.isActive, listState) {
        if (!session.isActive) return@LaunchedEffect
        var lastFrameMs = withFrameMillis { it }
        while (session.isActive) {
            val frameMs = withFrameMillis { it }
            val dtSec = ((frameMs - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = frameMs
            val speed = session.autoScrollSpeed
            if (speed != 0f) {
                val scrolled = listState.scrollBy(speed * dtSec)
                if (scrolled != 0f) {
                    applyRangeAt(session.pointerY)
                }
            }
        }
    }

    return this.pointerInput(listState) {
        val touchSlop = viewConfiguration.touchSlop
        val longPressTimeout = viewConfiguration.longPressTimeoutMillis

        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial
            )
            if (!latestEnabled) return@awaitEachGesture
            val downPos = down.position
            if (latestTrailingExcludePx > 0f && downPos.x >= size.width - latestTrailingExcludePx) {
                return@awaitEachGesture
            }
            val inHotzone = latestIsMultiSelect && downPos.x <= hotzonePx
            var started = false

            try {
                if (inHotzone) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break

                        val dx = abs(change.position.x - downPos.x)
                        val dy = abs(change.position.y - downPos.y)
                        if (dy > touchSlop && dy >= dx) {
                            started = true
                            change.consume()
                            val startIdx = itemIndexAtY(downPos.y)
                            val anchorItem = startIdx?.let { latestItems.getOrNull(it) }
                            val anchorKey = anchorItem?.takeIf { latestIsSelectable(it) }
                                ?.let { latestKeySelector(it) }
                            session.begin(startIdx, anchorKey, latestSelected, change.position.y)
                            applyRangeAt(change.position.y)
                            session.autoScrollSpeed = computeAutoScrollSpeed(change.position.y)
                            break
                        } else if (dx > touchSlop && dx > dy) {
                            break
                        }
                    }
                } else {
                    val cancelledBeforeTimeout = withTimeoutOrNull(longPressTimeout) {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: return@withTimeoutOrNull true
                            if (!change.pressed) return@withTimeoutOrNull true
                            val dx = abs(change.position.x - downPos.x)
                            val dy = abs(change.position.y - downPos.y)
                            if (dx > touchSlop || dy > touchSlop) {
                                return@withTimeoutOrNull true
                            }
                        }
                    }
                    val stillPressed = currentEvent.changes.any { it.id == down.id && it.pressed }
                    if (cancelledBeforeTimeout == null && stillPressed) {
                        val startIdx = itemIndexAtY(downPos.y)
                        val anchorItem = startIdx?.let { latestItems.getOrNull(it) }
                        if (anchorItem != null && latestIsSelectable(anchorItem)) {
                            started = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            val baseSel = if (latestIsMultiSelect) latestSelected else emptySet()
                            if (!latestIsMultiSelect) {
                                latestOnEnterMultiSelect()
                            }
                            session.begin(
                                startIndex = startIdx,
                                anchorKey = latestKeySelector(anchorItem),
                                selected = baseSel,
                                pointerY = downPos.y
                            )
                            applyRangeAt(downPos.y)
                        }
                    }
                }

                if (started) {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        change.consume()
                        session.pointerY = change.position.y
                        applyRangeAt(change.position.y)
                        session.autoScrollSpeed = computeAutoScrollSpeed(change.position.y)
                    }
                }
            } finally {
                if (started) {
                    val finalSelection = session.reset()
                    latestOnSelectionChange(finalSelection, true)
                }
            }
        }
    }
}