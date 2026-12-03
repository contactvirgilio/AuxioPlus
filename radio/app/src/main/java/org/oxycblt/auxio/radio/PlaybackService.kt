package org.oxycblt.auxio.radio

import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.guava.future
import org.oxycblt.auxio.radio.visualizer.VisualizerAudioProcessor
import org.oxycblt.auxio.radio.visualizer.VisualizerBuffer

/** Plays the streams in the background, with the notification and lock screen controls. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var retries = 0
    private lateinit var player: ExoPlayer

    /** Addresses already tried for the station playing, so a fallback is never tried twice. */
    private val tried = HashSet<String>()
    private var triedFor: String? = null
    private var bufferingSince = 0L
    private var network: android.net.ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        Favorites.init(this)
        val renderers =
            object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink =
                    DefaultAudioSink.Builder(context)
                        .setAudioProcessors(arrayOf(VisualizerAudioProcessor(VisualizerBuffer)))
                        .build()
            }
        val http =
            DefaultHttpDataSource.Factory()
                .setUserAgent(RadioBrowser.USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000)
        player =
            ExoPlayer.Builder(this, renderers)
                .setMediaSourceFactory(DefaultMediaSourceFactory(this).setDataSourceFactory(http))
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true,
                )
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    NowPlaying.isPlaying = isPlaying
                    if (isPlaying) {
                        retries = 0
                        keepWorkingAddress()
                    }
                }

                override fun onPlaybackStateChanged(state: Int) {
                    bufferingSince = if (state == Player.STATE_BUFFERING) android.os.SystemClock.elapsedRealtime() else 0L
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    retries = 0
                    // Only a different station starts the list of tried addresses afresh, not a
                    // fallback address of the same one (that would loop between addresses).
                    if (mediaItem?.mediaId == triedFor) return
                    tried.clear()
                    triedFor = mediaItem?.mediaId
                    mediaItem?.localConfiguration?.let { tried.add(key(it.uri.toString(), it.mimeType)) }
                }

                override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
                    NowPlaying.title = NowPlaying.clean(mediaMetadata.title)
                }

                override fun onPlayerError(error: PlaybackException) {
                    // A link that is gone (404, not audio) won't come back: go straight to another one.
                    val dead =
                        error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                            error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                    if (dead || retries >= MAX_RETRIES) {
                        tryAnotherAddress()
                        return
                    }
                    // Streams drop now and then. Try again a few times before giving up.
                    if (retries++ < MAX_RETRIES) {
                        handler.postDelayed(
                            {
                                // Not if the listener stopped or another station started meanwhile.
                                if (player.playWhenReady && player.playerError != null) {
                                    player.prepare()
                                    player.play()
                                }
                            },
                            RETRY_DELAY_MS * retries,
                        )
                    }
                }
            }
        )
        // The notification, lock screen and the app all read the song title through this, so a
        // station that sends code (XML, JSON) as its title shows the artist and song from it.
        val shown =
            object : androidx.media3.common.ForwardingPlayer(player) {
                override fun getMediaMetadata(): androidx.media3.common.MediaMetadata {
                    val m = super.getMediaMetadata()
                    val raw = m.title?.toString() ?: return m
                    val shown = NowPlaying.clean(raw)
                    if (shown == raw) return m
                    return m.buildUpon().setTitle(shown).setDisplayTitle(shown).build()
                }
            }
        session = MediaSession.Builder(this, shown).setCallback(Callback()).build()
        handler.postDelayed(watchdog, WATCHDOG_MS)
        watchNetwork()
    }

    /**
     * A stream that buffers for too long has usually died without saying so: start it again (this
     * counts as a retry, so a dead one moves on to another address).
     */
    private val watchdog: Runnable =
        object : Runnable {
            override fun run() {
                val since = bufferingSince
                if (since != 0L && player.playWhenReady &&
                    android.os.SystemClock.elapsedRealtime() - since > STALL_MS) {
                    bufferingSince = 0L
                    if (retries++ < MAX_RETRIES) {
                        player.prepare()
                        player.play()
                    } else {
                        tryAnotherAddress()
                    }
                }
                handler.postDelayed(this, WATCHDOG_MS)
            }
        }

    /** When the connection comes back, a station that was meant to be playing starts again. */
    private fun watchNetwork() {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback =
            object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(net: android.net.Network) {
                    handler.post {
                        if (player.playWhenReady && (player.playerError != null || player.playbackState == Player.STATE_IDLE)) {
                            retries = 0
                            player.prepare()
                            player.play()
                        }
                    }
                }
            }
        runCatching { cm.registerDefaultNetworkCallback(callback) }.onSuccess { network = callback }
    }

    /** The station's link failed for good: try the next address the directory or the link offers. */
    private fun tryAnotherAddress() {
        val item = player.currentMediaItem ?: return
        val index = player.currentMediaItemIndex
        val config = item.localConfiguration ?: return
        val current = config.uri.toString()
        if (triedFor != item.mediaId) {
            tried.clear()
            triedFor = item.mediaId
        }
        tried.add(key(current, config.mimeType))
        val original = item.requestMetadata.mediaUri?.toString() ?: current
        scope.launch {
            // Only now, with the link failing: ask its server what it really is (a playlist without
            // a playlist name, HLS), then the station's other addresses.
            val options = (listOf(current, original) + StreamResolver.fallbacks(item.mediaId, current)).distinct()
            for (option in options) {
                val stream = StreamResolver.resolve(option)
                // The same address counts as new if the server turned out to send HLS.
                if (!tried.add(key(stream.url, stream.mimeType))) continue
                if (!player.playWhenReady || player.currentMediaItem?.mediaId != item.mediaId) return@launch
                retries = 0
                player.replaceMediaItem(
                    index,
                    item.buildUpon().setUri(stream.url).setMimeType(stream.mimeType).build(),
                )
                player.prepare()
                player.play()
                return@launch
            }
            // Nothing else to try: it stays stopped with its error showing.
        }
    }

    private fun key(url: String, mimeType: String?) = url + "|" + mimeType.orEmpty()

    /**
     * When a station plays from a different address than the one saved in favourites (it moved), keep
     * the new one, so it works straight away next time.
     */
    private fun keepWorkingAddress() {
        val item = player.currentMediaItem ?: return
        val playing = item.localConfiguration?.uri?.toString() ?: return
        val saved = item.requestMetadata.mediaUri?.toString() ?: return
        if (playing == saved || tried.size < 2) return
        Favorites.byId(item.mediaId)?.let { if (it.url != playing) Favorites.update(it.copy(url = playing)) }
    }

    private inner class Callback : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            scope.future {
                retries = 0
                // Quick: no checking online, so a station starts at once. Only plain playlist links
                // are opened, all at the same time. The careful checks wait until a link fails.
                mediaItems
                    .map { item ->
                        async {
                            val uri = item.requestMetadata.mediaUri?.toString() ?: item.mediaId
                            val stream = StreamResolver.quick(uri)
                            item.buildUpon().setUri(stream.url).setMimeType(stream.mimeType).build()
                        }
                    }
                    .awaitAll()
                    .toMutableList()
            }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        network?.let { n -> runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(n) } }
        scope.cancel()
        session?.run {
            player.release()
            release()
        }
        session = null
        NowPlaying.isPlaying = false
        super.onDestroy()
    }

    private companion object {
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 2000L
        const val STALL_MS = 25_000L
        const val WATCHDOG_MS = 5_000L
    }
}

/** Shared playback state for the visualizer, which runs in the same process. */
object NowPlaying {
    @Volatile var isPlaying = false

    /** What the station says is playing right now, if anything. */
    @Volatile var title: String? = null

    /**
     * The song title to show. Some stations (Rádio Comercial) send XML or JSON instead of plain text:
     * the artist and song are read out of it ("Artist – Song"). Anything else that is code, or a
     * link, shows nothing.
     */
    fun clean(title: CharSequence?): String? {
        val t = title?.toString()?.trim().orEmpty()
        if (t.isEmpty()) return null
        if ('<' in t && '>' in t) return decode(xmlFields(t.replace("<![CDATA[", "").replace("]]>", "")))
        if (t.startsWith("{") || t.startsWith("[")) return decode(jsonFields(t))
        if (t.startsWith("http://") || t.startsWith("https://") || t.length > 150) return null
        return t
    }

    private val artistKey = Regex("(?i)artist|artista|interpret|performer|singer|author|autor")
    private val songKey = Regex("(?i)title|titulo|título|song|track|musica|música|cancion|canción|tema")
    private val notSong = Regex("(?i)program|show|station|album|label|next|prox|id\\b|url|image|cover|date|time|dur")

    /** The artist and song from whatever fields were found. */
    private fun decode(fields: List<Pair<String, String>>): String? {
        val values = fields.filter { it.second.isNotBlank() && it.second.length < 120 }
        val artist = values.firstOrNull { artistKey.containsMatchIn(it.first) && !notSong.containsMatchIn(it.first) }?.second
        val song =
            values.firstOrNull {
                songKey.containsMatchIn(it.first) && !artistKey.containsMatchIn(it.first) && !notSong.containsMatchIn(it.first)
            }?.second
        return when {
            artist != null && song != null -> "$artist – $song"
            else -> song ?: artist
        }
    }

    /** <TAG>text</TAG> pairs, and tag="text" attributes. Works on cut-off XML too. */
    private fun xmlFields(t: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        Regex("<([A-Za-z_][\\w:.-]*)[^>]*>([^<]+)</\\1>").findAll(t).forEach {
            out.add(it.groupValues[1] to unescape(it.groupValues[2]))
        }
        Regex("([A-Za-z_][\\w:.-]*)\\s*=\\s*\"([^\"]*)\"").findAll(t).forEach {
            out.add(it.groupValues[1] to unescape(it.groupValues[2]))
        }
        return out
    }

    /** "key": "value" pairs at any depth. */
    private fun jsonFields(t: String): List<Pair<String, String>> =
        Regex("\"([^\"]+)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(t)
            .map { it.groupValues[1] to it.groupValues[2].replace("\\\"", "\"").replace("\\/", "/") }
            .toList()

    private fun unescape(s: String) =
        s.trim()
            .replace("<![CDATA[", "").replace("]]>", "")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'").replace("&#39;", "'")
}
