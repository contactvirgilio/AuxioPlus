package org.oxycblt.auxio.radio.visualizer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import java.util.Random
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import org.oxycblt.auxio.radio.NowPlaying

/** The radio's visualizer styles, switched with a tap in the middle of the full screen page. */
enum class VisualizerStyle {
    /** A dot grid corner to corner: the middle is the bass, the edge the treble, like a speaker cone. */
    GRILLE,

    /** The sound wave itself, a glowing line across the screen. */
    SCOPE,

    /** Bars for each band growing up and down from a centre line. */
    MIRROR,

    /** Wobbly rings around the station tile: inner rings the bass, outer rings the treble. */
    RINGS,
}

/**
 * The full screen visualizer in four [VisualizerStyle]s. Colours are AuxioPlus palettes, fading to a
 * new one on each new song (or every 2.5 minutes); now and then a rare, legendary or unique preset
 * turns up and it sparkles. It follows whatever the station plays, music or voice.
 */
class RadioVisualizerView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    View(context, attrs, defStyleAttr) {
    private val buffer = VisualizerBuffer
    private val spectrum = Spectrum(FFT_SIZE)
    private val samples = FloatArray(FFT_SIZE)
    private val density = resources.displayMetrics.density
    private var acquired = false
    private var running = false
    private var lastFrameNanos = 0L
    private val frame = Runnable { onFrame() }

    private val levels = FloatArray(BANDS)
    /** Finer bands, for the bars and rings. */
    private val fine = FloatArray(FINE_BANDS)

    var style = VisualizerStyle.GRILLE
        set(value) {
            field = value
            invalidate()
        }

    /** The station's tile in the middle of the rings. */
    private var tileText = ""
    private var tileColor = 0
    private val tilePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tileTextPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }

    fun setTile(text: String, color: Int) {
        tileText = text
        tileColor = color
        invalidate()
    }

    private val linePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = android.graphics.Path()
    private val bar = RectF()
    private var phase = 0f
    private val wave = FloatArray(WAVE_POINTS)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val frameRect = RectF()

    // The grid, worked out again when the size changes.
    private var dotX = FloatArray(0)
    private var dotY = FloatArray(0)
    private var dotBand = IntArray(0)
    private var spacing = 0f

    // Palettes: the current one fades into the next.
    private val current = IntArray(Ramp.SIZE)
    private val next = IntArray(Ramp.SIZE)
    private val shown = IntArray(Ramp.SIZE)
    private var nextPreset: Preset? = null
    private var paletteReady = false
    private var paletteStart = 0L
    private var fadeStart = 0L
    private var lastSong: String? = null
    private var lastPaletteNow = 0L

    // Sparks for a fresh preset.
    private val random = Random()
    private val sparkX = FloatArray(MAX_SPARKS)
    private val sparkY = FloatArray(MAX_SPARKS)
    private val sparkVx = FloatArray(MAX_SPARKS)
    private val sparkVy = FloatArray(MAX_SPARKS)
    private val sparkLife = FloatArray(MAX_SPARKS)
    private var sparkUntil = 0L
    private var sparkLimit = 0
    private var sparkRate = 0f

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        update()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        update()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stop()
    }

    private fun update() {
        if (isAttachedToWindow && windowVisibility == VISIBLE) start() else stop()
    }

    private fun start() {
        if (running) return
        running = true
        if (!acquired) {
            buffer.acquire()
            acquired = true
        }
        lastFrameNanos = 0L
        postOnAnimation(frame)
    }

    private fun stop() {
        running = false
        removeCallbacks(frame)
        if (acquired) {
            buffer.release()
            acquired = false
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // No frame: the grille runs from corner to corner, half a step in from each edge.
        frameRect.set(0f, 0f, w.toFloat(), h.toFloat())
        spacing = max(14f * density, min(w, h) / 15f)
        val inset = spacing / 2
        val cols = ((frameRect.width() - inset * 2) / spacing).toInt() + 1
        val rows = ((frameRect.height() - inset * 2) / spacing).toInt() + 1
        val left = frameRect.centerX() - (cols - 1) * spacing / 2
        val top = frameRect.centerY() - (rows - 1) * spacing / 2
        val cx = frameRect.centerX()
        val cy = frameRect.centerY()
        val far = hypot((cols - 1) * spacing / 2, (rows - 1) * spacing / 2)
        val n = cols * rows
        dotX = FloatArray(n)
        dotY = FloatArray(n)
        dotBand = IntArray(n)
        for (r in 0 until rows) for (c in 0 until cols) {
            val i = r * cols + c
            dotX[i] = left + c * spacing
            dotY[i] = top + r * spacing
            val d = hypot(dotX[i] - cx, dotY[i] - cy) / far
            dotBand[i] = (d * BANDS).toInt().coerceIn(0, BANDS - 1)
        }
    }

    private fun onFrame() {
        if (!running) return
        val now = System.nanoTime()
        val dt =
            if (lastFrameNanos == 0L) 1f / 60f
            else ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, MAX_FRAME_TIME)
        lastFrameNanos = now
        // When stopped, act on silence so the dots settle down instead of freezing.
        if (!NowPlaying.isPlaying || !buffer.read(samples, FFT_SIZE)) samples.fill(0f)
        spectrum.analyze(samples)
        val maxFrequency = min(Spectrum.MAX_FREQUENCY, buffer.sampleRate / 2f)
        for (band in 0 until BANDS) {
            val low = Spectrum.logFrequency(band.toFloat() / BANDS, maxFrequency)
            val high = Spectrum.logFrequency((band + 1f) / BANDS, maxFrequency)
            val db = spectrum.peakDecibels(low, high, buffer.sampleRate)
            val target = ((db - FLOOR_DB) / -FLOOR_DB).coerceIn(0f, 1f)
            levels[band] = if (target > levels[band]) target else max(target, levels[band] - FALL_PER_SECOND * dt)
        }
        if (style == VisualizerStyle.MIRROR || style == VisualizerStyle.RINGS) {
            for (band in 0 until FINE_BANDS) {
                val low = Spectrum.logFrequency(band.toFloat() / FINE_BANDS, maxFrequency)
                val high = Spectrum.logFrequency((band + 1f) / FINE_BANDS, maxFrequency)
                val db = spectrum.peakDecibels(low, high, buffer.sampleRate)
                val target = ((db - FLOOR_DB) / -FLOOR_DB).coerceIn(0f, 1f)
                fine[band] = if (target > fine[band]) target else max(target, fine[band] - FALL_PER_SECOND * dt)
            }
        }
        if (style == VisualizerStyle.SCOPE) takeWave()
        phase += dt * (0.6f + 2.4f * levels[0])
        updatePalette()
        invalidate()
        postOnAnimation(frame)
    }

    private fun updatePalette() {
        val now = SystemClock.elapsedRealtime()
        if (!paletteReady) {
            PaletteMaker.next(current)
            nextPreset = PaletteMaker.next(next)
            paletteStart = now
            lastSong = NowPlaying.title
            paletteReady = true
        }
        // A new song, or a long time on one palette, fades into the next. The timer waits while stopped.
        val song = NowPlaying.title
        if (!NowPlaying.isPlaying && lastPaletteNow != 0L) paletteStart += now - lastPaletteNow
        lastPaletteNow = now
        if (fadeStart == 0L && (song != lastSong || now - paletteStart >= MAX_PALETTE_MS)) {
            lastSong = song
            fadeStart = now
            nextPreset?.let(::sparkle)
        }
        var t = 0f
        if (fadeStart != 0L) {
            t = ((now - fadeStart).toFloat() / FADE_MS).coerceIn(0f, 1f)
            if (t >= 1f) {
                next.copyInto(current)
                nextPreset = PaletteMaker.next(next)
                fadeStart = 0L
                paletteStart = now
                t = 0f
            }
        }
        for (i in 0 until Ramp.SIZE) shown[i] = ColorUtils.blendARGB(current[i], next[i], t)
    }

    /** The rarer the preset, the more sparks and the longer they last. */
    private fun sparkle(preset: Preset) {
        val (limit, rate, ms) =
            when (preset.tier) {
                Tier.RARE -> Triple(30, 0.12f, 2200L)
                Tier.LEGENDARY -> Triple(70, 0.3f, 3200L)
                Tier.UNIQUE -> Triple(MAX_SPARKS, 0.5f, 4500L)
            }
        sparkLimit = limit
        sparkRate = rate
        sparkUntil = SystemClock.elapsedRealtime() + FADE_MS + ms
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        if (!paletteReady) return
        when (style) {
            VisualizerStyle.GRILLE -> drawGrille(canvas)
            VisualizerStyle.SCOPE -> drawScope(canvas)
            VisualizerStyle.MIRROR -> drawMirror(canvas)
            VisualizerStyle.RINGS -> drawRings(canvas)
        }
        drawSparks(canvas)
    }

    private fun drawGrille(canvas: Canvas) {
        val minR = spacing * 0.1f
        val maxR = spacing * 0.46f
        for (i in dotX.indices) {
            val level = levels[dotBand[i]]
            // Quiet dots stay small and dim in the palette's darkest colour.
            dotPaint.color = shown[(level * (Ramp.SIZE - 1)).toInt()]
            dotPaint.alpha = (70 + 185 * min(1f, level * 1.4f)).toInt()
            canvas.drawCircle(dotX[i], dotY[i], minR + (maxR - minR) * level, dotPaint)
        }
    }

    /**
     * The newest stretch of the wave, started where it crosses zero going up so a steady tone holds
     * still, and smoothed a little so it glows rather than buzzes.
     */
    private fun takeWave() {
        val span = WAVE_POINTS * WAVE_STEP
        var start = samples.size - span - 1
        val earliest = max(1, samples.size - span * 2)
        var i = start
        while (i > earliest) {
            if (samples[i - 1] < 0f && samples[i] >= 0f) {
                start = i
                break
            }
            i--
        }
        for (k in 0 until WAVE_POINTS) {
            var sum = 0f
            for (j in 0 until WAVE_STEP) sum += samples[start + k * WAVE_STEP + j]
            val v = sum / WAVE_STEP
            wave[k] = wave[k] + (v - wave[k]) * 0.6f
        }
    }

    private fun drawScope(canvas: Canvas) {
        val w = width.toFloat()
        val cy = height / 2f
        val amp = min(width, height) * 0.42f
        path.reset()
        for (k in 0 until WAVE_POINTS) {
            val x = w * k / (WAVE_POINTS - 1)
            // Fade the ends to the centre line, so the wave floats in the middle.
            val edge = kotlin.math.sin(Math.PI * k / (WAVE_POINTS - 1)).toFloat()
            val y = cy - (wave[k] * 2.2f).coerceIn(-1f, 1f) * amp * edge
            if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        linePaint.shader =
            android.graphics.LinearGradient(0f, 0f, w, 0f, shown[Ramp.SIZE / 4], shown[Ramp.SIZE - 1], android.graphics.Shader.TileMode.CLAMP)
        // A wide soft glow under a crisp line.
        linePaint.strokeWidth = 10f * density
        linePaint.alpha = 60
        canvas.drawPath(path, linePaint)
        linePaint.strokeWidth = 3f * density
        linePaint.alpha = 255
        canvas.drawPath(path, linePaint)
        linePaint.shader = null
    }

    private fun drawMirror(canvas: Canvas) {
        val w = width.toFloat()
        val cy = height / 2f
        val gap = w / FINE_BANDS
        val barW = gap * 0.62f
        val maxH = min(width, height) * 0.5f
        val r = barW / 2
        fillPaint.shader =
            android.graphics.LinearGradient(0f, cy - maxH, 0f, cy + maxH,
                intArrayOf(shown[Ramp.SIZE - 1], shown[Ramp.SIZE / 2], shown[Ramp.SIZE - 1]), null,
                android.graphics.Shader.TileMode.CLAMP)
        for (i in 0 until FINE_BANDS) {
            val level = fine[i]
            val h = max(barW / 2, level * maxH)
            val x = i * gap + (gap - barW) / 2
            bar.set(x, cy - h, x + barW, cy + h)
            fillPaint.alpha = (110 + 145 * level).toInt().coerceAtMost(255)
            canvas.drawRoundRect(bar, r, r, fillPaint)
        }
        fillPaint.shader = null
        fillPaint.alpha = 255
    }

    private fun drawRings(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val unit = min(width, height) / 2f
        val tile = 34f * density
        val first = tile * 0.9f
        val gap = (unit * 0.95f - first) / RINGS
        val perRing = FINE_BANDS / RINGS
        for (k in 0 until RINGS) {
            var level = 0f
            for (b in k * perRing until (k + 1) * perRing) level = max(level, fine[b])
            val base = first + gap * (k + 0.5f)
            val wobble = gap * 0.85f * level
            val lobes = 4 + k
            path.reset()
            val steps = 96
            for (j in 0..steps) {
                val a = (j.toFloat() / steps) * 2f * Math.PI.toFloat()
                val rr = base + wobble * (0.6f * kotlin.math.sin(lobes * a + phase * (1f + k * 0.15f)) +
                    0.4f * kotlin.math.sin((lobes + 3) * a - phase * 1.3f))
                val x = cx + rr * kotlin.math.cos(a)
                val y = cy + rr * kotlin.math.sin(a)
                if (j == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            linePaint.color = shown[((1f - k.toFloat() / RINGS) * 0.5f * (Ramp.SIZE - 1) + level * 0.5f * (Ramp.SIZE - 1)).toInt().coerceIn(0, Ramp.SIZE - 1)]
            linePaint.alpha = (255 * (1f - k * 0.1f) * (0.45f + 0.55f * level)).toInt().coerceIn(40, 255)
            linePaint.strokeWidth = max(2f, (7f - k * 0.6f)) * density
            canvas.drawPath(path, linePaint)
        }
        if (tileText.isNotEmpty()) {
            tilePaint.color = tileColor
            bar.set(cx - tile / 2, cy - tile / 2, cx + tile / 2, cy + tile / 2)
            canvas.drawRoundRect(bar, tile * 0.24f, tile * 0.24f, tilePaint)
            tileTextPaint.textSize = (if (tileText.length > 2) 11f else 14f) * density
            canvas.drawText(tileText, cx, cy - (tileTextPaint.descent() + tileTextPaint.ascent()) / 2, tileTextPaint)
        }
    }

    private fun drawSparks(canvas: Canvas) {
        val dt = 1f / 60f
        val sparkling = SystemClock.elapsedRealtime() < sparkUntil
        val size = 1.5f * density
        sparkPaint.color = shown[Ramp.SIZE - 1]
        for (i in 0 until MAX_SPARKS) {
            if (sparkLife[i] <= 0f) {
                if (!sparkling || i >= sparkLimit || dotX.isEmpty() || random.nextFloat() > sparkRate) continue
                val dot = random.nextInt(dotX.size)
                sparkX[i] = dotX[dot]
                sparkY[i] = dotY[dot]
                sparkVx[i] = (random.nextFloat() - 0.5f) * 60f * density
                sparkVy[i] = -(20f + random.nextFloat() * 70f) * density
                sparkLife[i] = 1f
            }
            sparkX[i] += sparkVx[i] * dt
            sparkY[i] += sparkVy[i] * dt
            sparkVy[i] += 120f * density * dt
            sparkLife[i] -= dt * 1.6f
            if (sparkLife[i] <= 0f) continue
            sparkPaint.alpha = (sparkLife[i] * 255).toInt().coerceIn(0, 255)
            canvas.drawCircle(sparkX[i], sparkY[i], size, sparkPaint)
        }
    }

    private companion object {
        const val FFT_SIZE = 4096
        const val FLOOR_DB = -70f
        const val BANDS = 14
        const val FINE_BANDS = 35
        const val RINGS = 7
        const val WAVE_POINTS = 256
        const val WAVE_STEP = 4
        const val FALL_PER_SECOND = 1.6f
        const val MAX_FRAME_TIME = 0.1f
        const val MAX_PALETTE_MS = 150_000L
        const val FADE_MS = 1500L
        const val MAX_SPARKS = 120
    }
}
