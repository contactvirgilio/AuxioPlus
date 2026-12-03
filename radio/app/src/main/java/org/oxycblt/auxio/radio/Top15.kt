package org.oxycblt.auxio.radio

import java.net.URLEncoder
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * The 15 most listened-to stations of Portugal and Spain, from the official audience studies:
 * Portugal from Marktest's Bareme Rádio (April 2026 wave), Spain from the EGM (2nd wave 2026),
 * generalist and music stations together by listeners. Shown when a country is picked with nothing
 * typed; typing still searches every station. Update these lists when the owner asks.
 *
 * Each entry is the name shown and what to look for in the directory; the directory's most played
 * match in that country is used (an exact name match first).
 */
object Top15 {
    class Entry(val name: String, val query: String)

    private val PT =
        listOf(
            Entry("Rádio Comercial", "Comercial"),
            Entry("RFM", "RFM"),
            Entry("Rádio Renascença", "Renascença"),
            Entry("M80", "M80"),
            Entry("RTP Antena 1", "Antena 1"),
            Entry("Cidade FM", "Cidade FM"),
            Entry("TSF", "TSF"),
            Entry("RTP Antena 3", "Antena 3"),
            Entry("Mega Hits", "Mega Hits"),
            Entry("Rádio Observador", "Observador"),
            Entry("Smooth FM", "Smooth FM"),
            Entry("CMR - Correio da Manhã Rádio", "Correio da Manh"),
            Entry("RTP Antena 2", "Antena 2"),
            Entry("Rádio Nova Era", "Nova Era"),
            Entry("Estação Orbital", "Orbital"),
        )

    private val ES =
        listOf(
            Entry("Cadena SER", "Cadena SER"),
            Entry("COPE", "COPE"),
            Entry("LOS40", "LOS40"),
            Entry("Onda Cero", "Onda Cero"),
            Entry("Cadena 100", "Cadena 100"),
            Entry("Cadena Dial", "Cadena Dial"),
            Entry("Rock FM", "Rock FM"),
            Entry("RAC1", "RAC1"),
            Entry("Radio Nacional (RNE)", "Radio Nacional"),
            Entry("esRadio", "esRadio"),
            Entry("Europa FM", "Europa FM"),
            Entry("Kiss FM", "Kiss FM"),
            Entry("LOS40 Classic", "LOS40 Classic"),
            Entry("Catalunya Ràdio", "Catalunya R"),
            Entry("Radio Marca", "Radio Marca"),
        )

    /** The favourites a new install starts with (owner's list, 2026-12-03), in this order. */
    private val STARTERS =
        listOf(
            Entry("Rádio Comercial", "Comercial"),
            Entry("TSF Rádio Notícias", "TSF"),
            Entry("M80", "M80"),
            Entry("Mega Hits", "Mega Hits"),
            Entry("Rádio Observador", "Observador"),
            Entry("Rádio Renascença", "Renascença"),
            Entry("CMR - Correio da Manhã Rádio", "Correio da Manh"),
        )

    /** The starter favourites, looked up in the directory (Portugal). Ones not found are left out. */
    suspend fun starters(): List<Station> =
        withContext(Dispatchers.IO) {
            coroutineScope {
                STARTERS.map { e -> async { runCatching { find(e, "PT") }.getOrNull() } }.awaitAll()
            }
        }.filterNotNull().distinctBy { it.url }

    private val cache = HashMap<String, List<Station>>()

    fun has(country: String?) = country == "PT" || country == "ES"

    /** The top stations found in the directory, in ranking order. Ones not found are left out. */
    suspend fun get(country: String): List<Station> {
        cache[country]?.let { return it }
        // A list found in the last week shows at once, even offline.
        val saved = load(country)
        if (saved != null && System.currentTimeMillis() - saved.first < WEEK) {
            cache[country] = saved.second
            return saved.second
        }
        val entries = if (country == "PT") PT else ES
        val found =
            withContext(Dispatchers.IO) {
                coroutineScope {
                    entries.map { e -> async { runCatching { find(e, country) }.getOrNull() } }.awaitAll()
                }
            }
        val list = found.filterNotNull().distinctBy { it.url }
        // Only keep a full answer, so a bad connection is tried again next time.
        if (list.size >= entries.size - 2) {
            cache[country] = list
            store(country, list)
        }
        // Offline or the directory is down: an older list is better than none.
        if (list.size < entries.size - 2 && saved != null) return saved.second
        if (list.isEmpty()) error("No stations found")
        return list
    }

    private const val WEEK = 7 * 86_400_000L
    private var prefs: android.content.SharedPreferences? = null

    fun init(context: android.content.Context) {
        if (prefs == null) prefs = context.applicationContext.getSharedPreferences("top15", android.content.Context.MODE_PRIVATE)
    }

    private fun load(country: String): Pair<Long, List<Station>>? {
        val p = prefs ?: return null
        val raw = p.getString(country, null) ?: return null
        return runCatching {
                val array = JSONArray(raw)
                p.getLong("${country}_at", 0) to List(array.length()) { Station.fromJson(array.getJSONObject(it)) }
            }
            .getOrNull()
    }

    private fun store(country: String, list: List<Station>) {
        val p = prefs ?: return
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        p.edit().putString(country, array.toString()).putLong("${country}_at", System.currentTimeMillis()).apply()
    }

    private fun plain(s: String) =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^a-z0-9]+"), "")

    fun find(e: Entry, country: String): Station? {
        val q = URLEncoder.encode(e.query, "UTF-8")
        val json =
            RadioBrowser.get(
                "/json/stations/search?name=$q&countrycode=$country&hidebroken=true&order=clickcount&reverse=true&limit=10"
            )
        val array = JSONArray(json)
        val stations = RadioBrowser.parse(array)
        if (stations.isEmpty()) return null
        // An exact name first, then the most played.
        val want = setOf(plain(e.name), plain(e.query))
        val best = stations.firstOrNull { plain(it.name) in want } ?: stations.first()
        return best.copy(name = e.name)
    }
}
