/*
 * Copyright (c) 2026 Auxio Project
 * PaletteCircleDrawable.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.oxycblt.auxio.playback.visualizer

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import kotlin.math.sin

/**
 * The colour circle in Now Playing and fullscreen. It shows the colours on screen with a white
 * ring, and tells at a glance what they are: random colours stay still, a hand-picked palette
 * glows and pulses (soft blue for rare, strong gold for legendary, changing colours for unique),
 * and a saved palette gets a dashed ring that slowly turns around it. The effects reach a little
 * past the circle, so it is drawn with room around it.
 */
class PaletteCircleDrawable(
    colors: IntArray,
    banded: Boolean,
    private val tier: Tier?,
    private val sizePx: Int,
    private val density: Float,
) : Drawable() {
    private val inner: Drawable =
        GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                when {
                    banded -> colors.flatMap { listOf(it, it) }.toIntArray()
                    colors.size == 1 -> intArrayOf(colors[0], colors[0])
                    colors.all { it == 0 } -> intArrayOf(Color.GRAY, Color.GRAY)
                    else -> colors
                },
            )
            .apply { shape = GradientDrawable.OVAL }
    private val ring =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2 * density
            color = Color.WHITE
        }
    private val dashes =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2 * density
            color = Color.WHITE
        }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dashPath = Path()
    private val start = SystemClock.uptimeMillis()
    private val tick = Runnable { invalidateSelf() }

    override fun getIntrinsicWidth() = sizePx

    override fun getIntrinsicHeight() = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX()
        val cy = b.exactCenterY()
        val r = minOf(b.width(), b.height()) / 2f - ring.strokeWidth / 2
        val seconds = (SystemClock.uptimeMillis() - start) / 1000f

        glowColor(seconds)?.let { (color, strength) ->
            val reach = r + (4 + 6 * strength) * density
            glow.shader =
                RadialGradient(
                    cx, cy, reach,
                    intArrayOf(color, color, Color.TRANSPARENT),
                    floatArrayOf(0f, r / reach, 1f),
                    Shader.TileMode.CLAMP,
                )
            canvas.drawCircle(cx, cy, reach, glow)
        }

        inner.setBounds(b)
        inner.draw(canvas)
        canvas.drawCircle(cx, cy, r, ring)

        if (tier == Tier.SAVED) {
            val orbit = r + 5 * density
            val dash = (2 * Math.PI * orbit / 12).toFloat()
            dashes.pathEffect = DashPathEffect(floatArrayOf(dash * 0.6f, dash * 0.4f), 0f)
            dashPath.rewind()
            dashPath.addCircle(cx, cy, orbit, Path.Direction.CW)
            canvas.save()
            // One turn every six seconds.
            canvas.rotate(seconds * 60f % 360f, cx, cy)
            canvas.drawPath(dashPath, dashes)
            canvas.restore()
        }

        if (tier != null) {
            // About 30 frames a second is plenty for a slow glow, and easier on the battery.
            unscheduleSelf(tick)
            scheduleSelf(tick, SystemClock.uptimeMillis() + 33)
        }
    }

    /** The glow's colour and how far it reaches right now (0 to 1), or none. */
    private fun glowColor(seconds: Float): Pair<Int, Float>? {
        fun pulse(period: Float) = (0.5f + 0.5f * sin(seconds * 2 * Math.PI / period)).toFloat()
        return when (tier) {
            Tier.RARE -> withAlpha(0xFF78BEFF.toInt(), 0.35f + 0.45f * pulse(2.4f)) to pulse(2.4f)
            Tier.LEGENDARY -> withAlpha(0xFFFFC83C.toInt(), 0.45f + 0.5f * pulse(1.8f)) to pulse(1.8f)
            Tier.UNIQUE -> {
                val hue = seconds * 160f % 360f
                withAlpha(Color.HSVToColor(floatArrayOf(hue, 0.7f, 1f)), 0.85f) to 0.8f
            }
            else -> null
        }
    }

    private fun withAlpha(color: Int, alpha: Float) =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).toInt() shl 24)

    override fun setAlpha(alpha: Int) {}

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        /** The circle for what is on screen now. */
        fun current(sizePx: Int, density: Float): PaletteCircleDrawable {
            val preset = VisualizerView.showing
            return if (preset != null) {
                PaletteCircleDrawable(preset.colors, preset.banded, preset.tier, sizePx, density)
            } else {
                PaletteCircleDrawable(VisualizerView.onScreen.copyOf(), false, null, sizePx, density)
            }
        }
    }
}
