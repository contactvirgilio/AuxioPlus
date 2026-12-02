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

