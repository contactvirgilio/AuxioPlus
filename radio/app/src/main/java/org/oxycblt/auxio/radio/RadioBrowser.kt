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
            val array = JSONArray(get(path))
            val seen = HashSet<String>()
            buildList {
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

    private fun get(path: String): String {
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

/** Turns .pls and .m3u playlist links into the stream they point to. Others pass through. */
object StreamResolver {
    suspend fun resolve(url: String): String =
        withContext(Dispatchers.IO) {
            val path = url.substringBefore('?').lowercase()
            if (!path.endsWith(".pls") && !path.endsWith(".m3u")) return@withContext url
            runCatching {
                    RadioBrowser.fetchText(url, 64 * 1024)
                        .lineSequence()
                        .map { line ->
                            val t = line.trim()
                            // .pls lines look like "File1=http://...", .m3u lines are bare URLs.
                            if (t.startsWith("http")) t else t.substringAfter('=', "").trim()
                        }
                        .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
                }
                .getOrNull() ?: url
        }
}
