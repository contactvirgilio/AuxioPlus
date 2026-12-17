package org.oxycblt.auxio.radio.visualizer

import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Date
import androidx.core.view.isVisible
import org.oxycblt.auxio.radio.Favorites
import org.oxycblt.auxio.radio.NowPlaying
import org.oxycblt.auxio.radio.PlayerConnection
import org.oxycblt.auxio.radio.R
import org.oxycblt.auxio.radio.databinding.ActivityVisualizerBinding

/**
 * The speaker grille visualizer on the whole screen, with the time of day at the top and AuxioPlus's
 * pill at the bottom (station, and the artist and song when the station says). No buttons: the back
 * gesture leaves it. Only the middle of the screen (between the top
 * quarter and the bottom fifth) reacts to touch, split in three columns:
 * - Left: double tap for the previous favourite (looping), drag up or down for the brightness.
 * - Middle: tap to play or stop, long press to add or remove the station from favourites.
 * - The pill: tap to play or stop.
 * - Right: double tap for the next favourite (looping), drag up or down for the volume.
 * - Two fingers swiping down: switch between the bars and the rings (remembered).
 * Like AuxioPlus: a play or stop icon pops in the middle, a heart pops or breaks for favourites,
 * the pill shows a heart for favourite stations and the brightness and volume show a level bar.
 */
class VisualizerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityVisualizerBinding
    private lateinit var audioManager: AudioManager
    private lateinit var player: PlayerConnection
    private var downX = 0f
    private var downY = 0f
    private var adjusting = false
    private var adjustingBrightness = false
    private var ignoring = false
    private var startLevel = 0f
    private val hideLevel = Runnable { binding.visualizerLevel.animate().alpha(0f).start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        org.oxycblt.auxio.radio.DayNight.apply(this)
        super.onCreate(savedInstanceState)
        binding = ActivityVisualizerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC

        // Use the whole screen, including behind the camera cutout, with the system bars hidden.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        WindowInsetsControllerCompat(window, binding.root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        Favorites.init(this)
        player = PlayerConnection(this) { c ->
            val station = c.currentMediaItem?.mediaMetadata?.station?.toString()
            val song = NowPlaying.clean(c.mediaMetadata.title)
            showPill(listOfNotNull(station, song).joinToString(" – "))
        }
        binding.visualizerFull.style = savedStyle()
        binding.visualizerPill.setOnClickListener { togglePlaying() }
        // The heart in the pill follows the favourites, wherever they change.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Favorites.stations.collect { refreshPill() }
            }
        }
    }

    private val prefs by lazy { getSharedPreferences("visualizer", MODE_PRIVATE) }

    private fun savedStyle() =
        VisualizerStyle.entries.firstOrNull { it.name == prefs.getString(KEY_STYLE, null) } ?: VisualizerStyle.MIRROR

    /** The next style, looping, and keep it for next time. */
    private fun nextStyle() {
        val all = VisualizerStyle.entries
        val style = all[(binding.visualizerFull.style.ordinal + 1) % all.size]
        binding.visualizerFull.style = style
        prefs.edit().putString(KEY_STYLE, style.name).apply()
    }

    private val clock = Runnable { tick() }
    private val timeFormat = SimpleDateFormat("HH:mm", PT)
    private val dateFormat = SimpleDateFormat("EEEE, d MMM", PT)

    override fun onStart() {
        super.onStart()
        tick()
    }

    override fun onStop() {
        binding.visualizerClock.removeCallbacks(clock)
        super.onStop()
    }

    /** Show the time, and wake again at the start of the next minute. */
    private fun tick() {
        val now = Date()
        binding.visualizerClock.text = timeFormat.format(now)
        binding.visualizerDate.text = dateFormat.format(now).replace("-feira", "").replace(".", "").uppercase(PT)
        binding.visualizerClock.removeCallbacks(clock)
        binding.visualizerClock.postDelayed(clock, 60_000L - System.currentTimeMillis() % 60_000L + 50)
    }

    /**
     * AuxioPlus's pill: as wide as what it says, up to 85% of the narrow side of the screen. Longer
     * text ends in "…" (the radio has no scrolling text).
     */
    /** Turning the phone keeps this page (and its colours); only the pill is fitted again. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val text = binding.visualizerPill.text.toString()
        binding.visualizerPill.text = ""
        showPill(text)
    }

    private var pillText = ""
    private var pillHeart = false

    private fun showPill(text: String) {
        pillText = text
        refreshPill()
    }

    /** The pill's text, with a heart in front when the station is a favourite. */
    private fun refreshPill() {
        val pill = binding.visualizerPill
        val text = pillText
        val heart = player.currentStation()?.let(Favorites::contains) ?: false
        pill.isVisible = text.isNotBlank()
        if (text.isBlank() || (pill.text.toString() == text && heart == pillHeart)) return
        pillHeart = heart
        pill.text = text
        val density = resources.displayMetrics.density
        val icon =
            if (heart) {
                androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_favorite)?.mutate()?.apply {
                    setTint(HEART_COLOR)
                    val size = (14 * density).toInt()
                    setBounds(0, 0, size, size)
                }
            } else null
        pill.setCompoundDrawablesRelative(icon, null, null, null)
        pill.compoundDrawablePadding = (8 * density).toInt()
        val iconWidth = if (icon != null) icon.bounds.width() + pill.compoundDrawablePadding else 0
        val metrics = resources.displayMetrics
        val max = (minOf(metrics.widthPixels, metrics.heightPixels) * PILL_MAX_WIDTH).toInt()
        val width =
            (pill.paint.measureText(text) + pill.paddingLeft + pill.paddingRight + iconWidth + 2).toInt()
        pill.layoutParams = pill.layoutParams.apply { this.width = minOf(width, max) }
    }

    /** Play or stop, and pop the matching icon in the middle of the screen. */
    private fun togglePlaying() {
        val c = player.controller ?: return
        val stopping = c.isPlaying || c.playWhenReady
        player.togglePlaying()
        val icon = binding.visualizerPlayIcon
        icon.setImageResource(if (stopping) R.drawable.ic_stop else R.drawable.ic_play)
        icon.removeCallbacks(hidePlayIcon)
        icon.animate().cancel()
        icon.alpha = 0f
        icon.scaleX = 0.8f
        icon.scaleY = 0.8f
        icon.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
        icon.postDelayed(hidePlayIcon, 700L)
    }

    private val hidePlayIcon = Runnable {
        binding.visualizerPlayIcon.animate().alpha(0f).setDuration(350).start()
    }

    private val gestures by lazy {
        GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (zone(e.x) != Zone.MIDDLE) return false
                    togglePlaying()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (zone(e.x) != Zone.MIDDLE || adjusting) return
                    val station = player.currentStation() ?: return
                    val added = Favorites.toggle(station)
                    binding.visualizerLevel.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (added) binding.visualizerHeart.pop() else binding.visualizerHeart.breakApart()
                    refreshPill()
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    when (zone(e.x)) {
                        Zone.LEFT -> {
                            player.stepFavorite(-1)
                            showMessage(getString(R.string.desc_prev))
                        }
                        Zone.RIGHT -> {
                            player.stepFavorite(1)
                            showMessage(getString(R.string.desc_next))
                        }
                        Zone.MIDDLE -> {}
                    }
                    return true
                }
            },
        )
    }

    private enum class Zone {
        LEFT,
        MIDDLE,
        RIGHT,
    }

    private fun zone(x: Float): Zone {
        val third = binding.root.width / 3f
        return when {
            x < third -> Zone.LEFT
            x < third * 2 -> Zone.MIDDLE
            else -> Zone.RIGHT
        }
    }

    /** Only the middle of the screen reacts, so the system edge gestures are never in the way. */
    private fun inActiveBand(y: Float): Boolean {
        val h = binding.root.height
        return y >= h * BAND_TOP && y <= h * BAND_BOTTOM
    }

    // Two fingers swiping down in the middle of the screen switch the style, as they open the
    // palettes in AuxioPlus.
    private var twoFinger = false
    private var twoFingerStartY = 0f

    private fun averageY(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) sum += event.getY(i)
        return sum / event.pointerCount
    }

    /** Returns true while a two finger touch is going on, so the one finger gestures stay out. */
    private fun trackTwoFingers(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> twoFinger = false
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 2 && inActiveBand(averageY(event))) {
                    twoFinger = true
                    twoFingerStartY = averageY(event)
                    adjusting = false
                    gestures.onTouchEvent(
                        MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    )
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && event.pointerCount >= 2 &&
                    averageY(event) - twoFingerStartY > binding.root.height * 0.12f
                ) {
                    twoFingerStartY = Float.MAX_VALUE
                    binding.root.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    nextStyle()
                }
            }
        }
        return twoFinger
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (trackTwoFingers(event)) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) ignoring = !inActiveBand(event.y)
        if (ignoring) return super.dispatchTouchEvent(event)
        gestures.onTouchEvent(event)
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                adjusting = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!adjusting) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (abs(dy) > slop && abs(dy) > abs(dx) * 1.5f && zone(downX) != Zone.MIDDLE) {
                        adjusting = true
                        adjustingBrightness = zone(downX) == Zone.LEFT
                        startLevel = if (adjustingBrightness) brightness() else volume()
                    }
                }
                if (adjusting) {
                    val level =
                        (startLevel + (downY - event.y) / (binding.root.height * 0.7f)).coerceIn(0f, 1f)
                    if (adjustingBrightness) setBrightness(level) else setVolume(level)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun volume() =
        audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    private fun setVolume(level: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (level * max).roundToInt(), 0)
        showLevel(getString(R.string.lbl_volume), level)
    }

    private fun brightness(): Float {
        val set = window.attributes.screenBrightness
        if (set >= 0f) return set
        // Follow the system setting until the first change.
        return try {
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
        } catch (e: Settings.SettingNotFoundException) {
            0.5f
        }
    }

    private fun setBrightness(level: Float) {
        val attributes = window.attributes
        // Never go fully black, or the screen would be unusable.
        attributes.screenBrightness = level.coerceAtLeast(0.01f)
        window.attributes = attributes
        showLevel(getString(R.string.lbl_brightness), level)
    }

    private fun showLevel(label: String, level: Float) {
        val brightness = label == getString(R.string.lbl_brightness)
        val slider = if (brightness) binding.visualizerBrightness else binding.visualizerVolume
        slider.show(level, brightness)
        // Each bar fades on its own timer, so showing one never leaves the other stuck.
        val hide = if (brightness) hideBrightness else hideVolume
        slider.removeCallbacks(hide)
        slider.animate().cancel()
        slider.alpha = 1f
        slider.postDelayed(hide, LEVEL_MS)
    }

    private val hideBrightness =
        Runnable { binding.visualizerBrightness.animate().alpha(0f).setDuration(350).start() }
    private val hideVolume =
        Runnable { binding.visualizerVolume.animate().alpha(0f).setDuration(350).start() }

    private fun showMessage(text: String) {
        val view = binding.visualizerLevel
        view.text = text
        view.removeCallbacks(hideLevel)
        view.animate().cancel()
        view.alpha = 1f
        view.postDelayed(hideLevel, LEVEL_MS)
    }

    private companion object {
        const val BAND_TOP = 0.25f
        const val BAND_BOTTOM = 0.82f
        const val LEVEL_MS = 900L
        const val PILL_MAX_WIDTH = 0.85f
        const val KEY_STYLE = "style"
        val PT = java.util.Locale("pt", "PT")
        const val HEART_COLOR = 0xFFFF4F6D.toInt()
    }
}
