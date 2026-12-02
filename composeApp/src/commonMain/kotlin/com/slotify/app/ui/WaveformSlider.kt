package com.slotify.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.slotify.app.waveform.WaveformData
import com.slotify.app.waveform.argbFromFrequencyHz
import com.slotify.app.waveform.floorPeak

/**
 * SoundCloud-style seek bar: vertical amplitude bars colored by dominant
 * frequency (rainbow spectrum). Progress fill dims unplayed bars; thumb is a
 * thin playhead. No waveform data → plain centre line (still seekable).
 *
 * Seek semantics match Material Slider: drag/tap sets fraction; [onSeekFinished]
 * commits to the player.
 */
@Composable
fun WaveformSlider(
    valueFraction: Float,
    waveformData: WaveformData?,
    modifier: Modifier = Modifier,
    height: Dp = 48.dp,
    enabled: Boolean = true,
    onSeek: (Float) -> Unit,
    onSeekFinished: (Float) -> Unit,
) {
    val density = LocalDensity.current
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val fraction = (dragFraction ?: valueFraction).coerceIn(0f, 1f)
    val primary = Color(0xFF4DD0E1)
    val dimPrimary = primary.copy(alpha = 0.35f)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .pointerInput(enabled, waveformData) {
                if (!enabled) return@pointerInput
                val w = size.width.toFloat().coerceAtLeast(1f)
                fun fracFrom(x: Float) = (x / w).coerceIn(0f, 1f)
                detectTapGestures(
                    onPress = { offset ->
                        val f = fracFrom(offset.x)
                        dragFraction = f
                        onSeek(f)
                        tryAwaitRelease()
                        val end = dragFraction ?: f
                        dragFraction = null
                        onSeekFinished(end)
                    },
                )
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val w = size.width.toFloat().coerceAtLeast(1f)
                detectHorizontalDragGestures(
                    onDragStart = { offset -> dragFraction = (offset.x / w).coerceIn(0f, 1f) },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        val cur = dragFraction ?: fraction
                        val next = (cur + dragAmount / w).coerceIn(0f, 1f)
                        dragFraction = next
                        onSeek(next)
                    },
                    onDragEnd = {
                        val end = dragFraction ?: fraction
                        dragFraction = null
                        onSeekFinished(end)
                    },
                    onDragCancel = {
                        dragFraction = null
                    },
                )
            },
    ) {
        val bars = waveformData?.bars
        val midY = size.height / 2f
        if (bars.isNullOrEmpty()) {
            // Placeholder track until analysis lands.
            drawLine(
                color = dimPrimary,
                start = Offset(0f, midY),
                end = Offset(size.width, midY),
                strokeWidth = with(density) { 2.dp.toPx() },
            )
            drawPlayhead(fraction, primary, size.height)
            return@Canvas
        }

        val n = bars.size
        val slot = size.width / n
        val barW = (slot * 0.72f).coerceAtLeast(1f)
        val playedIdx = fraction * n
        for (i in 0 until n) {
            val peak = floorPeak(bars[i].peak, min = 0.05f)
            val barH = (peak * (size.height * 0.92f)).coerceAtLeast(with(density) { 2.dp.toPx() })
            val left = i * slot + (slot - barW) / 2f
            val played = i < playedIdx
            val alpha = if (played) 1f else 0.38f
            val color = Color(argbFromFrequencyHz(bars[i].freqHz, alpha = alpha))
            val top = midY - barH / 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(left, top),
                size = Size(barW, barH),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
            )
        }
        drawPlayhead(fraction, primary, size.height)
    }
}

private fun DrawScope.drawPlayhead(fraction: Float, color: Color, heightPx: Float) {
    val x = fraction * size.width
    drawLine(
        color = color,
        start = Offset(x, 0f),
        end = Offset(x, heightPx),
        strokeWidth = with(this) { 2.dp.toPx() },
    )
}
