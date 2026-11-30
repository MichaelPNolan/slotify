package com.slotify.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Crystal plate under the playing track row: soft diffusion, hairline edge
 * glow, and a diagonal light reflection that sweeps across. Text keeps its
 * normal theme colors — this replaces the old full invert.
 */
@Composable
fun Modifier.playingRowCrystal(corner: Dp = 8.dp): Modifier {
    val transition = rememberInfiniteTransition(label = "playingCrystal")
    val sweep by transition.animateFloat(
        initialValue = -1.2f,
        targetValue = 1.4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep",
    )

    val primary = MaterialTheme.colorScheme.primary
    val surface = MaterialTheme.colorScheme.surface

    return this.drawBehind {
        val r = corner.toPx()
        val clip = Path().apply {
            addRoundRect(
                RoundRect(
                    0f,
                    0f,
                    size.width,
                    size.height,
                    CornerRadius(r, r),
                ),
            )
        }

        clipPath(clip) {
            // Frosted crystal base — vertical diffusion, cooler at the floor.
            drawRoundRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color.White.copy(alpha = 0.07f),
                        primary.copy(alpha = 0.12f),
                        surface.copy(alpha = 0.04f),
                        primary.copy(alpha = 0.16f),
                    ),
                    startY = 0f,
                    endY = size.height,
                ),
                cornerRadius = CornerRadius(r, r),
            )

            // Simulated light reflection: skewed band sweeping L → R.
            val band = size.width * 0.38f
            val x = sweep * (size.width + band) - band
            val skew = size.height * 0.45f
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = 0.04f),
                        Color.White.copy(alpha = 0.20f),
                        Color.White.copy(alpha = 0.05f),
                        Color.Transparent,
                    ),
                    start = Offset(x - skew, 0f),
                    end = Offset(x + band, size.height),
                ),
                size = Size(size.width, size.height),
            )

            // Soft trailing glow behind the bright core of the sweep.
            val soft = band * 1.6f
            val sx = x - soft * 0.25f
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(
                        Color.Transparent,
                        primary.copy(alpha = 0.10f),
                        Color.Transparent,
                    ),
                    start = Offset(sx - skew, 0f),
                    end = Offset(sx + soft, size.height),
                ),
                size = Size(size.width, size.height),
            )
        }

        // Diffused edge — two strokes (wide dim + thin bright) read as glow.
        drawRoundRect(
            brush = Brush.horizontalGradient(
                colors = listOf(
                    primary.copy(alpha = 0.15f),
                    Color.White.copy(alpha = 0.28f),
                    primary.copy(alpha = 0.40f),
                    Color.White.copy(alpha = 0.28f),
                    primary.copy(alpha = 0.15f),
                ),
            ),
            cornerRadius = CornerRadius(r, r),
            style = Stroke(width = 3.dp.toPx()),
            alpha = 0.55f,
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.22f),
            cornerRadius = CornerRadius(r, r),
            style = Stroke(width = 1.dp.toPx()),
        )
        // Top specular lip — crystal catches light along the upper edge.
        drawCrystalTopLip(width = size.width, height = size.height, radius = r)
    }
}

private fun DrawScope.drawCrystalTopLip(width: Float, height: Float, radius: Float) {
    val lip = Path().apply {
        moveTo(radius, 1.5f)
        lineTo(width - radius, 1.5f)
    }
    drawPath(
        path = lip,
        brush = Brush.horizontalGradient(
            colors = listOf(
                Color.Transparent,
                Color.White.copy(alpha = 0.55f),
                Color.Transparent,
            ),
        ),
        style = Stroke(width = 2.dp.toPx()),
    )
}
