package io.github.shmemcat.shmemplay.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.shmemcat.shmemplay.R
import kotlin.math.roundToInt

@Stable
internal class QueueDragState {
    var id by mutableStateOf<String?>(null)
        private set
    var fromIndex by mutableIntStateOf(-1)
        private set
    var targetIndex by mutableIntStateOf(-1)
        private set
    var delta by mutableFloatStateOf(0f)
        private set

    fun begin(value: String, index: Int = -1) {
        id = value
        fromIndex = index
        targetIndex = index
        delta = 0f
    }

    fun move(amount: Float, order: List<String>, rowHeight: Float) {
        val from = resolveFrom(order)
        if (from >= 0) {
            fromIndex = from
            delta = (delta + amount).coerceIn(-from * rowHeight, (order.lastIndex - from) * rowHeight)
            targetIndex = (from + (delta / rowHeight).roundToInt()).coerceIn(0, order.lastIndex.coerceAtLeast(0))
        }
    }

    fun moveIndexed(amount: Float, count: Int, rowHeight: Float) {
        val from = fromIndex
        if (from in 0 until count) {
            delta = (delta + amount).coerceIn(-from * rowHeight, ((count - 1) - from) * rowHeight)
            targetIndex = (from + (delta / rowHeight).roundToInt()).coerceIn(0, (count - 1).coerceAtLeast(0))
        }
    }

    fun clear() {
        id = null
        fromIndex = -1
        targetIndex = -1
        delta = 0f
    }

    fun target(order: List<String>, rowHeight: Float): Int {
        val from = resolveFrom(order)
        return (from + (delta / rowHeight).roundToInt()).coerceIn(0, order.lastIndex.coerceAtLeast(0))
    }

    fun translation(value: String, order: List<String>, rowHeight: Float): Float {
        if (value == id) return delta
        val from = resolveFrom(order)
        if (from < 0) return 0f
        val to = (from + (delta / rowHeight).roundToInt()).coerceIn(0, order.lastIndex.coerceAtLeast(0))
        val index = order.indexOf(value)
        return neighbourOffset(index, from, to, rowHeight)
    }

    fun neighbourTranslation(index: Int, rowHeight: Float): Float {
        val from = fromIndex
        val to = targetIndex
        if (from < 0 || to < 0) return 0f
        return neighbourOffset(index, from, to, rowHeight)
    }

    fun reordered(order: List<String>, rowHeight: Float): List<String> {
        val from = resolveFrom(order)
        if (from < 0) return order
        val to = (from + (delta / rowHeight).roundToInt()).coerceIn(0, order.lastIndex.coerceAtLeast(0))
        return order.toMutableList().also { it.add(to, it.removeAt(from)) }
    }

    private fun resolveFrom(order: List<String>): Int {
        val activeId = id ?: return -1
        if (fromIndex in order.indices && order[fromIndex] == activeId) return fromIndex
        return order.indexOf(activeId)
    }

    private fun neighbourOffset(index: Int, from: Int, to: Int, rowHeight: Float): Float = when {
        index < 0 -> 0f
        to > from && index in (from + 1)..to -> -rowHeight
        to < from && index in to until from -> rowHeight
        else -> 0f
    }
}

@Composable
internal fun Modifier.draggedRow(
    index: Int,
    id: String,
    drag: QueueDragState,
    height: Dp,
): Modifier {
    val rowHeight = with(LocalDensity.current) { height.toPx() }
    val isDragged = drag.id == id
    val neighbourTarget = if (isDragged || drag.id == null) 0f else drag.neighbourTranslation(index, rowHeight)
    val animated by animateFloatAsState(neighbourTarget, label = "Queue drop gap")
    return this
        .zIndex(if (isDragged) 1f else 0f)
        .graphicsLayer {
            translationY = when {
                drag.id == null -> 0f
                isDragged -> drag.delta
                else -> animated
            }
            shadowElevation = if (isDragged) 8.dp.toPx() else 0f
        }
}

@Suppress("ModifierFactoryExtensionFunction")
@Composable
internal fun draggedRow(id: String, order: List<String>, drag: QueueDragState, height: Dp): Modifier {
    val rowHeight = with(LocalDensity.current) { height.toPx() }
    val isDragged = drag.id == id
    val target = if (isDragged) 0f else drag.translation(id, order, rowHeight)
    val animated by animateFloatAsState(target, label = "Queue drop gap")
    return Modifier
        .zIndex(if (isDragged) 1f else 0f)
        .graphicsLayer {
            translationY = when {
                drag.id == null -> 0f
                isDragged -> drag.delta
                else -> animated
            }
            shadowElevation = if (isDragged) 8.dp.toPx() else 0f
        }
}

@Composable
internal fun QueueDragHandle(
    id: String,
    order: List<String>,
    drag: QueueDragState,
    height: Dp,
    enabled: Boolean = true,
    index: Int = -1,
    onMove: (List<String>) -> Unit,
) {
    val rowHeight = with(LocalDensity.current) { height.toPx() }
    val latestOrder by rememberUpdatedState(order)
    val latestIndex by rememberUpdatedState(index)
    val latestMove by rememberUpdatedState(onMove)
    Box(
        Modifier
            .size(28.dp, 48.dp)
            .pointerInput(id, enabled, rowHeight) {
                if (enabled) {
                    detectDragGestures(
                        onDragStart = {
                            val resolved = if (latestIndex in latestOrder.indices && latestOrder[latestIndex] == id) {
                                latestIndex
                            } else {
                                latestOrder.indexOf(id)
                            }
                            drag.begin(id, resolved)
                        },
                        onDragCancel = drag::clear,
                        onDragEnd = {
                            val result = drag.reordered(latestOrder, rowHeight)
                            if (result != latestOrder) latestMove(result)
                            drag.clear()
                        },
                    ) { change, amount ->
                        change.consume()
                        drag.moveIndexed(amount.y, latestOrder.size, rowHeight)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        PlayerIcon(R.drawable.ic_grip_vertical, "Drag to reorder", Modifier.size(20.dp))
    }
}
