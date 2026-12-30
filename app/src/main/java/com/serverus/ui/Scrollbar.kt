package com.serverus.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlin.math.roundToInt

/** 목록이 한 화면을 넘을 때. at: 지금 위치(0~1), size: 전체 중 보이는 비율, rows: 위로 넘길 수 있는 줄 수 */
private data class Bar(val at: Float, val size: Float, val rows: Float, val cols: Int)

private fun bar(s: LazyGridState): Bar? {
    val i = s.layoutInfo; val v = i.visibleItemsInfo
    if (v.isEmpty() || !s.canScrollForward && !s.canScrollBackward) return null
    val cols = v.maxOf { it.column } + 1; val total = (i.totalItemsCount + cols - 1) / cols
    // 이름이 두 줄이면 높이가 달라서 보이는 줄의 평균으로 어림한다
    val shown = v.last().row - v.first().row + 1
    val h = (v.maxOf { it.offset.y + it.size.height } - v.first().offset.y).toFloat() / shown
    if (h <= 0) return null
    val fit = (i.viewportSize.height - i.beforeContentPadding - i.afterContentPadding) / h
    val rows = (total - fit).coerceAtLeast(.01f)
    val now = v.first().row - v.first().offset.y / h
    val at = if (!s.canScrollForward) 1f else if (!s.canScrollBackward) 0f else (now / rows).coerceIn(0f, 1f)
    return Bar(at, (fit / total).coerceIn(0f, 1f), rows, cols)
}

/** 오른쪽 가장자리의 스크롤바. 잡고 끌면 긴 목록도 한 번에 넘긴다. */
@Composable
fun BoxScope.Scrollbar(s: LazyGridState) {
    val b = remember(s) { derivedStateOf { bar(s) } }
    val here by remember(b) { derivedStateOf { b.value != null } }
    if (!here) return
    var drag by remember(s) { mutableStateOf<Float?>(null) }
    val jump = remember(s) { Channel<Float>(Channel.CONFLATED) }
    LaunchedEffect(s) { for (f in jump) { val x = b.value ?: continue; val r = f * x.rows; val h = s.layoutInfo.visibleItemsInfo.firstOrNull()?.size?.height ?: 0; s.scrollToItem(r.toInt() * x.cols, ((r - r.toInt()) * h).roundToInt()) } }
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(28.dp)) {
        val full = constraints.maxHeight.toFloat(); val min = with(LocalDensity.current) { 56.dp.toPx() }
        val tall by remember(b, full) { derivedStateOf { (full * (b.value?.size ?: 1f)).coerceIn(minOf(min, full), full) } }
        val place = remember { arrayOfNulls<LayoutCoordinates>(1) }
        Box(Modifier.offset { IntOffset(0, ((full - tall) * (drag ?: b.value?.at ?: 0f)).roundToInt()) }
            .fillMaxWidth().height(with(LocalDensity.current) { tall.toDp() }).systemGestureExclusion()
            .onPlaced { place[0] = it }
            .pointerInput(s, full) { awaitEachGesture {
                // 막대가 손가락을 따라 움직이므로, 움직인 양을 더하면 빠르게 끌 때 어긋난다. 화면 기준 위치로 셈한다.
                fun y(c: PointerInputChange) = place[0]?.takeIf { it.isAttached }?.localToRoot(c.position)?.y
                val d = awaitFirstDown(); d.consume()
                val y0 = y(d) ?: return@awaitEachGesture; val from = b.value?.at ?: 0f
                drag = from
                try { while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == d.id } ?: break
                    val f = (from + ((y(c) ?: break) - y0) / (full - tall).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    if (f != drag) { drag = f; jump.trySend(f) }
                    c.consume(); if (!c.pressed) break
                } } finally { drag = null }
            } }, Alignment.CenterEnd) {
            Box(Modifier.padding(end = 4.dp, top = 2.dp, bottom = 2.dp).fillMaxHeight().width(if (drag != null) 10.dp else 6.dp).background(if (drag != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .6f), CircleShape))
        }
    }
}
