package com.meteorcam.app.ui.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun AutoMark(on: Boolean, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val fill = when {
        !enabled -> scheme.surfaceVariant.copy(alpha = 0.4f)
        on -> scheme.primary
        else -> Color.Transparent
    }
    val ink = when {
        !enabled -> scheme.onSurfaceVariant.copy(alpha = 0.45f)
        on -> scheme.onPrimary
        else -> scheme.onSurface
    }
    val stroke = if (on && enabled) scheme.primary else scheme.onSurfaceVariant.copy(alpha = if (enabled) 0.7f else 0.3f)
    Box(
        modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(fill)
            .border(1.5.dp, stroke, CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text("A", color = ink, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
    }
}

@Composable
fun StepButton(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(if (enabled) scheme.surfaceVariant else scheme.surfaceVariant.copy(alpha = 0.4f))
            .semantics { contentDescription = description }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.4f),
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Wide ruler. The center needle stays put and the scale slides under it.
 * The camera value changes only when the needle settles on a new mark.
 */
@Composable
fun ValueRuler(
    index: Int,
    count: Int,
    major: BooleanArray,
    labels: Array<String>,
    valueText: String,
    description: String,
    enabled: Boolean,
    windowStops: Float,
    onIndex: (Int) -> Unit,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val mark = if (enabled) scheme.primary else scheme.primary.copy(alpha = 0.4f)
    val tick = scheme.onSurface.copy(alpha = if (enabled) 0.72f else 0.28f)
    val fine = scheme.onSurface.copy(alpha = if (enabled) 0.38f else 0.16f)
    val labelColor = scheme.onSurfaceVariant.copy(alpha = if (enabled) 0.9f else 0.4f)
    val ink = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.5f)
    val pick = rememberUpdatedState(onIndex)
    val finish = rememberUpdatedState(onFinished)
    val indexNow = rememberUpdatedState(index)
    val countNow = rememberUpdatedState(count)
    val windowNow = rememberUpdatedState(windowStops.coerceAtLeast(4f))
    var shown by remember(count) { mutableFloatStateOf(index.toFloat()) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(index, count, dragging) {
        val last = (count - 1).coerceAtLeast(0).toFloat()
        val target = index.toFloat().coerceIn(0f, last)
        if (dragging) return@LaunchedEffect
        if (abs(shown - target) < 0.01f) {
            shown = target
            return@LaunchedEffect
        }
        val anim = Animatable(shown)
        anim.animateTo(target, tween(110)) { shown = value }
    }
    val labelPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = android.graphics.Paint.Align.CENTER
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(76.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(scheme.surfaceVariant.copy(alpha = if (enabled) 0.85f else 0.4f))
            .semantics { contentDescription = "$description $valueText" }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        val last = (countNow.value - 1).coerceAtLeast(0)
                        // One full-width swipe covers enough of the scale that min to max is under three swipes.
                        val travel = (countNow.value / RULER_SWIPES).coerceAtLeast(windowNow.value)
                        val delta = -dragAmount / size.width.toFloat() * travel
                        val next = (shown + delta).coerceIn(0f, last.toFloat())
                        shown = next
                        val nearest = next.roundToInt().coerceIn(0, last)
                        if (nearest != indexNow.value) pick.value(nearest)
                    },
                    onDragEnd = {
                        dragging = false
                        finish.value()
                    },
                    onDragCancel = {
                        dragging = false
                        finish.value()
                    },
                )
            },
    ) {
        Text(
            valueText,
            color = ink,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 3.dp),
        )
        Canvas(Modifier.fillMaxSize().padding(top = 22.dp)) {
            val last = (count - 1).coerceAtLeast(0)
            val spacing = size.width / windowNow.value
            val center = size.width / 2f
            val baseline = size.height * 0.46f
            val majorHeight = 16.dp.toPx()
            val minorHeight = 8.dp.toPx()
            val selected = shown.roundToInt().coerceIn(0, last)
            for (markIndex in 0..last) {
                val x = center + (markIndex - shown) * spacing
                if (x < -4f || x > size.width + 4f) continue
                val isMajor = markIndex < major.size && major[markIndex]
                val active = markIndex == selected
                val height = if (isMajor) majorHeight else minorHeight
                drawLine(
                    color = if (active) mark else if (isMajor) tick else fine,
                    start = Offset(x, baseline - height),
                    end = Offset(x, baseline),
                    strokeWidth = if (active) 2.5.dp.toPx() else if (isMajor) 1.6.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
            labelPaint.color = labelColor.toArgb()
            labelPaint.textSize = 11.dp.toPx()
            var previousLabel = -1000f
            val minGap = 46.dp.toPx()
            for (markIndex in 0..last) {
                if (markIndex >= labels.size || labels[markIndex].isEmpty()) continue
                val x = center + (markIndex - shown) * spacing
                if (x < 8f || x > size.width - 8f) continue
                if (x - previousLabel < minGap) continue
                drawContext.canvas.nativeCanvas.drawText(labels[markIndex], x, baseline + 16.dp.toPx(), labelPaint)
                previousLabel = x
            }
            drawLine(
                color = mark,
                start = Offset(center, baseline - majorHeight - 4.dp.toPx()),
                end = Offset(center, baseline + 2.dp.toPx()),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

/** Full-width swipes that cover the whole ruler, from the low end to the high end. */
private const val RULER_SWIPES = 2.5f
