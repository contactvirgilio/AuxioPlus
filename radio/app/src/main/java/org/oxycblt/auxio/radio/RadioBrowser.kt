package org.oxycblt.auxio.radio

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** Searches the free, community-run radio-browser.info directory. */
object RadioBrowser {
    private val servers =
        listOf(
            "https://all.api.radio-browser.info",
            "https://de1.api.radio-browser.info",
            "https://de2.api.radio-browser.info",
            "https://fi1.api.radio-browser.info",
        )
    private var working = servers.first()

    /**
     * Stations whose name matches [query], most popular first, in [country] (an ISO code like "PT")
     * or anywhere. With no query, a country gives every station it has; no country gives the top 50.
     */
    suspend fun search(query: String, country: String? = null): List<Station> =
        withContext(Dispatchers.IO) {
            val order = "hidebroken=true&order=clickcount&reverse=true"
            val name = URLEncoder.encode(query.trim(), "UTF-8")
            val path =
                when {
                    country != null && query.isBlank() -> "/json/stations/bycountrycodeexact/$country?$order"
                    country != null -> "/json/stations/search?$order&countrycode=$country&name=$name"
                    query.isBlank() -> "/json/stations/topclick/50?hidebroken=true"
                    else -> "/json/stations/search?limit=100&$order&name=$name"
                }
            parse(JSONArray(get(path)))
        }

    /** Directory entries as stations, without repeats. */
    fun parse(array: JSONArray): List<Station> {
        val seen = HashSet<String>()
        return buildList {
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val url = o.optString("url_resolved").ifBlank { o.optString("url") }
                if (url.isBlank() || !seen.add(url)) continue
                val codec = o.optString("codec").takeIf { it.isNotBlank() && it != "UNKNOWN" }
                val bitrate = o.optInt("bitrate").takeIf { it > 0 }?.let { "${it}k" }
                // Country names in Portuguese, from the code ("ES" → "Espanha").
                val code = o.optString("countrycode")
                val country =
                    if (code.length == 2) java.util.Locale("", code).getDisplayCountry(PT).ifBlank { o.optString("country") }
                    else o.optString("country")
                val place =
                    listOf(o.optString("state"), country)
                        .filter { it.isNotBlank() }
                        .joinToString(", ")
                val quality = listOfNotNull(codec, bitrate).joinToString(" ")
                add(
                    Station(
                        id = o.optString("stationuuid").ifBlank { Station.newId() },
                        name = o.optString("name").trim().ifBlank { url },
                        url = url,
                        logo = o.optString("favicon"),
                        info = listOf(quality, place).filter { it.isNotBlank() }.joinToString(" · "),
                        homepage = o.optString("homepage"),
                        country = o.optString("countrycode"),
                    )
                )
            }
        }
    }

    fun get(path: String): String {
        var last: Exception? = null
        for (server in listOf(working) + servers.filter { it != working }) {
            try {
                val text = fetchText(server + path)
                working = server
                return text
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("No server")
    }

    fun fetchText(url: String, maxBytes: Int = 24 * 1024 * 1024): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 10000
        connection.setRequestProperty("User-Agent", USER_AGENT)
        try {
            if (connection.responseCode !in 200..299) error("HTTP ${connection.responseCode}")
            return connection.inputStream.use { input ->
                val bytes = input.readNBytesCompat(maxBytes)
                String(bytes, Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) {
            val n = read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private val PT = java.util.Locale("pt", "PT")

    const val USER_AGENT = "AuxioRadio/1.2 (https://github.com/contactvirgilio/AuxioPlus)"
}

/** A playable address, and its type when the address doesn't say (HLS without ".m3u8"). */
data class Stream(val url: String, val mimeType: String? = null)

/**
 * Makes station links playable, whatever form they come in:
 * - playlist links (.pls, .m3u, .asx, .xspf), by extension or by what the server says it sends,
 *   become the stream they point to (following one more playlist inside if needed);
 * - HLS playlists are kept and marked as HLS, so they play even without ".m3u8" in the address;
 * - anything that can't be checked is passed through unchanged, so a slow server never blocks play.
 * And, when a station stops working, finds other addresses for it (see [fallbacks]).
 */
object StreamResolver {
    private val audioExt = Regex("\\.(mp3|aac|aacp|m4a|ogg|oga|opus|flac|wav)$")
    private val playlistExt = Regex("\\.(pls|m3u|asx|xspf)$")

    /**
     * For starting a station: no network at all, except for links that are plainly playlists
     * (.pls, .m3u, .asx, .xspf), which have to be opened to find the stream. Fast.
     */
    suspend fun quick(url: String): Stream {
        val fixed = fix(url)
        val path = fixed.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".m3u8")) return Stream(fixed, androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        if (!playlistExt.containsMatchIn(path)) return Stream(fixed)
        return resolve(fixed)
    }

    /** The careful version, asking the server what it sends: only used once a link has failed. */
    suspend fun resolve(url: String): Stream =
        withContext(Dispatchers.IO) { runCatching { resolveNow(fix(url), 0) }.getOrNull() ?: Stream(fix(url)) }

    /** "radio.pt/live" becomes "http://radio.pt/live"; spaces are trimmed. */
    fun fix(url: String): String {
        val t = url.trim().replace(" ", "%20")
        return if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "http://$t"
    }

    private fun resolveNow(url: String, depth: Int): Stream {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".m3u8")) return Stream(url, androidx.media3.common.MimeTypes.APPLICATION_M3U8)
        if (audioExt.containsMatchIn(path)) return Stream(url)
        // Ask the server what it sends; read the start only if it's a playlist or text.
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 5000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", RadioBrowser.USER_AGENT)
        try {
            val type = c.contentType?.lowercase().orEmpty()
            val final = c.url.toString()
            val looksPlaylist =
                playlistExt.containsMatchIn(path) || "mpegurl" in type || "scpls" in type || "pls" in type ||
                    "x-ms-asf" in type || "xspf" in type || type.startsWith("text/") || "ms-asx" in type
            if (!looksPlaylist) return Stream(final)
            val text = c.inputStream.use { it.readNBytes64k() }
            if ("#EXT-X-" in text) return Stream(final, androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            val inner = firstLink(text) ?: return Stream(final)
            return if (depth < 1) resolveNow(inner, depth + 1) else Stream(inner)
        } finally {
            c.disconnect()
        }
    }

    private fun java.io.InputStream.readNBytes64k(): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < 64 * 1024) {
            val n = read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** The first stream link in a .pls, .m3u, .asx or .xspf playlist. */
    private fun firstLink(text: String): String? {
        Regex("(?i)<ref\\s+href\\s*=\\s*\"([^\"]+)\"").find(text)?.let { return it.groupValues[1].trim() }
        Regex("(?i)<location>\\s*([^<]+?)\\s*</location>").find(text)?.let { return it.groupValues[1].trim() }
        return text.lineSequence()
            .map { line ->
                val t = line.trim()
                // .pls lines look like "File1=http://...", .m3u lines are bare URLs.
                if (t.startsWith("http", true)) t else t.substringAfter('=', "").trim()
            }
            .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /**
     * Other addresses to try when a station's link fails, best first: the directory's current
     * addresses for it (stations move servers), then the plain http version of an https link.
     */
    suspend fun fallbacks(stationId: String, url: String): List<String> =
        withContext(Dispatchers.IO) {
            val out = LinkedHashSet<String>()
            runCatching {
                val array = org.json.JSONArray(RadioBrowser.get("/json/stations/byuuid/$stationId"))
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    o.optString("url_resolved").takeIf { it.startsWith("http") }?.let(out::add)
                    o.optString("url").takeIf { it.startsWith("http") }?.let(out::add)
                }
            }
            if (url.startsWith("https://", true)) out.add("http://" + url.substring(8))
            out.remove(url)
            out.toList()
        }
}
