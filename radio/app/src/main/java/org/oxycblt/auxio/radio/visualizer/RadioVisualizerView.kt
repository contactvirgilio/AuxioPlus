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
import kotlin.math.max
import kotlin.math.min
import org.oxycblt.auxio.radio.NowPlaying

/** The radio's two visualizer styles, switched with a tap in the middle of the full screen page. */
enum class VisualizerStyle {
    /** Bars for each band growing up and down from a centre line. The default. */
    MIRROR,

    /** Wobbly rings from the centre out: inner rings the bass, outer rings the treble. */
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

    /** One level per band, bass first. */
    private val fine = FloatArray(FINE_BANDS)
    private var idleDrawn = false

    /**
     * The small version in the now-playing card: nine bars in a black rounded square, no sparks.
     */
    var compact = false
        set(value) {
            field = value
            if (value) {
                val radius = 12f * density
                outlineProvider =
                    object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: android.graphics.Outline) {
                            outline.setRoundRect(0, 0, view.width, view.height, radius)
                        }
                    }
                clipToOutline = true
            }
            invalidate()
        }

    var style = VisualizerStyle.MIRROR
        set(value) {
            field = value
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
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }


    // The colours on screen, shared by every visualizer (see SharedPalette).
    private val shown = SharedPalette.shown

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

    private fun onFrame() {
        if (!running) return
        val now = System.nanoTime()
        val dt =
            if (lastFrameNanos == 0L) 1f / 60f
            else ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, MAX_FRAME_TIME)
        lastFrameNanos = now
        // When stopped, act on silence so the bars and rings settle down instead of freezing.
        if (!NowPlaying.isPlaying || !buffer.read(samples, FFT_SIZE)) samples.fill(0f)
        spectrum.analyze(samples)
        val maxFrequency = min(Spectrum.MAX_FREQUENCY, buffer.sampleRate / 2f)
        run {
            for (band in 0 until FINE_BANDS) {
                val low = Spectrum.logFrequency(band.toFloat() / FINE_BANDS, maxFrequency)
                val high = Spectrum.logFrequency((band + 1f) / FINE_BANDS, maxFrequency)
                val db = spectrum.peakDecibels(low, high, buffer.sampleRate)
                val target = ((db - FLOOR_DB) / -FLOOR_DB).coerceIn(0f, 1f)
                fine[band] = if (target > fine[band]) target else max(target, fine[band] - FALL_PER_SECOND * dt)
            }
        }
        phase += dt * (0.6f + 2.4f * fine[0])
        updatePalette()
        // Stopped and settled: draw once more, then look four times a second instead of every frame,
        // so a visualizer left open on a stopped station uses almost no battery.
        val still = !NowPlaying.isPlaying && !SharedPalette.fading && fine.all { it < 0.005f }
        if (still) {
            if (!idleDrawn) invalidate()
            idleDrawn = true
            postDelayed(frame, IDLE_MS)
        } else {
            idleDrawn = false
            invalidate()
            postOnAnimation(frame)
        }
    }

    private fun updatePalette() {
        SharedPalette.update()?.let(::sparkle)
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
        if (!SharedPalette.ready) return
        when (style) {
            VisualizerStyle.MIRROR -> drawMirror(canvas)
            VisualizerStyle.RINGS -> drawRings(canvas)
        }
        if (!compact) drawSparks(canvas)
    }

    private fun drawMirror(canvas: Canvas) {
        val w = width.toFloat()
        val cy = height / 2f
        val count = if (compact) COMPACT_BARS else FINE_BANDS
        val pad = if (compact) w * 0.12f else 0f
        val gap = (w - pad * 2) / count
        val barW = gap * 0.62f
        val maxH = min(width, height) * (if (compact) 0.38f else 0.5f)
        val r = barW / 2
        fillPaint.shader =
            android.graphics.LinearGradient(0f, cy - maxH, 0f, cy + maxH,
                intArrayOf(shown[Ramp.SIZE - 1], shown[Ramp.SIZE / 2], shown[Ramp.SIZE - 1]), null,
                android.graphics.Shader.TileMode.CLAMP)
        for (i in 0 until count) {
            // The small version takes the loudest of each group of bands.
            var level = 0f
            for (b in i * FINE_BANDS / count until (i + 1) * FINE_BANDS / count) level = max(level, fine[b])
            val h = max(barW / 2, level * maxH)
            val x = pad + i * gap + (gap - barW) / 2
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
        // Nothing in the middle: the rings start close to the centre.
        val first = unit * 0.08f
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
    }

    private fun drawSparks(canvas: Canvas) {
        val dt = 1f / 60f
        val sparkling = SystemClock.elapsedRealtime() < sparkUntil
        val size = 1.5f * density
        sparkPaint.color = shown[Ramp.SIZE - 1]
        for (i in 0 until MAX_SPARKS) {
            if (sparkLife[i] <= 0f) {
                if (!sparkling || i >= sparkLimit || width == 0 || random.nextFloat() > sparkRate) continue
                // From anywhere across the middle of the screen, where the bars and rings are.
                sparkX[i] = random.nextFloat() * width
                sparkY[i] = height * (0.3f + random.nextFloat() * 0.4f)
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
        const val FINE_BANDS = 35
        const val COMPACT_BARS = 9
        const val IDLE_MS = 250L
        const val RINGS = 7
        const val FALL_PER_SECOND = 1.6f
        const val MAX_FRAME_TIME = 0.1f
        const val MAX_PALETTE_MS = 150_000L
        const val FADE_MS = 1500L
        const val MAX_SPARKS = 120
    }
}

/**
 * The palette, kept in one place for the whole app: turning the phone, opening the full screen from
 * the mini visualizer or coming back carries on with the same colours instead of starting new ones.
 * The current palette fades into the next on a new song, or after 2.5 minutes of playing.
 */
object SharedPalette {
    private val current = IntArray(Ramp.SIZE)
    private val next = IntArray(Ramp.SIZE)
    val shown = IntArray(Ramp.SIZE)
    private var nextPreset: Preset? = null
    var ready = false
        private set
    private var paletteStart = 0L
    private var fadeStart = 0L
    private var lastSong: String? = null
    private var lastNow = 0L

    val fading
        get() = fadeStart != 0L

    /** Move the colours on. Returns the preset when a fade into one starts, for its sparkle. */
    fun update(): Preset? {
        val now = SystemClock.elapsedRealtime()
        if (!ready) {
            PaletteMaker.next(current)
            nextPreset = PaletteMaker.next(next)
            paletteStart = now
            lastSong = NowPlaying.title
            ready = true
        }
        var sparkle: Preset? = null
        // The timer waits while stopped, and while no visualizer is on screen.
        val gap = now - lastNow
        if (lastNow != 0L && (!NowPlaying.isPlaying || gap > 1000L)) paletteStart += gap
        lastNow = now
        val song = NowPlaying.title
        if (fadeStart == 0L && (song != lastSong || now - paletteStart >= MAX_PALETTE_MS)) {
            lastSong = song
            fadeStart = now
            sparkle = nextPreset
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
        return sparkle
    }

    private const val MAX_PALETTE_MS = 150_000L
    private const val FADE_MS = 1500L
}
