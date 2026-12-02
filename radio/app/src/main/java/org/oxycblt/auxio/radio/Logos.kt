package org.oxycblt.auxio.radio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.edit
import androidx.core.view.isVisible
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Finds a logo for every station as hard as Futebol finds club crests (Apps/Futebol), trying in turn:
 * 1. the logo the directory (or the user) gave,
 * 2. other entries for the same station in the directory, which often have the logo,
 * 3. the station's website (from the directory, or announced by the stream itself): its app icon
 *    (apple-touch-icon), a large site icon, then its share image,
 * 4. Wikipedia, in the station's language first (Portuguese, Spanish), then English, with several
 *    spellings of the name, including non-free logos (pilicense=any, as Futebol does),
 * 5. Google's site icon service at 256 px.
 * A logo under [GOOD_SIZE] px or a wide banner only counts if nothing better turns up.
 *
 * As in Futebol: logos are kept on the phone (files/logos), so they show offline; a found logo is
 * looked up again after 30 days and a clean miss after 3, keeping the old one if that fails; a miss
 * caused by a network error is tried once more and not remembered; Wikipedia is asked gently (one
 * request every 350 ms, one retry after a 429).
 */
object Logos {
    private const val TAG = "Logos"
    private const val GOOD_SIZE = 96
    private const val SAVE_SIZE = 192
    private const val DAY = 86_400_000L
    private const val UA = "AuxioRadio/1.3 (https://github.com/contactvirgilio/AuxioPlus)"
    private val bitmaps = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pending = HashSet<String>()
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val lookupError = ThreadLocal<Boolean>()
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var dir: java.io.File

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.getSharedPreferences("logos2", Context.MODE_PRIVATE)
        dir = java.io.File(context.filesDir, "logos").apply { mkdirs() }
    }

    /** Forget a station's logo, so it is looked up again (after its logo address was edited). */
    fun forget(id: String) {
        if (!::prefs.isInitialized) return
        prefs.edit { remove(id).remove("${id}_at") }
        bitmaps.remove(id)
        java.io.File(dir, "$id.png").delete()
    }

    fun load(image: ImageView, letter: TextView, station: Station) {
        init(image.context)
        letter.text = station.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"
        (image.parent as? View)?.clipToOutline = true // Rounded corners.
        val id = station.id
        image.tag = id
        val cached = bitmaps.get(id)
        show(image, letter, cached)
        val known = prefs.getString(id, null)
        val age = System.currentTimeMillis() - prefs.getLong("${id}_at", 0)
        val fresh = known != null && age < (if (known.isEmpty()) 3 else 30) * DAY
        if (cached != null && fresh) return
        if (!pending.add(id)) {
            // Already being found: show it when it arrives.
            waiting.getOrPut(id) { ArrayList() }.add(image to letter)
            return
        }
        waiting.getOrPut(id) { ArrayList() }.add(image to letter)
        pool.execute {
            val file = java.io.File(dir, "$id.png")
            // What's on the phone shows straight away, even offline.
            var bitmap = if (file.exists()) BitmapFactory.decodeFile(file.path) else null
            if (bitmap != null) post(id, bitmap)
            if (bitmap == null || !fresh) {
                var hit: Pair<String, Bitmap>? = null
                var errored = false
                for (attempt in 0 until 2) {
                    if (attempt > 0) Thread.sleep(12_000)
                    lookupError.set(false)
                    hit = runCatching { find(station) }.getOrNull()
                    errored = lookupError.get() == true
                    if (hit != null || !errored) break // A clean miss is final; an error gets one more try.
                }
                val now = System.currentTimeMillis()
                when {
                    hit != null -> {
                        val url = hit.first
                        val saved = scale(hit.second)
                        bitmap = saved
                        runCatching { file.outputStream().use { saved.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                        prefs.edit { putString(id, url).putLong("${id}_at", now) }
                        main.post { keepForFavorite(station, url) }
                    }
                    // Nothing new: keep the old logo and ask again next month.
                    bitmap != null -> prefs.edit { putLong("${id}_at", now) }
                    // A miss from an error is not remembered.
                    !errored -> prefs.edit { putString(id, "").putLong("${id}_at", now) }
                }
                Log.i(TAG, "logo for ${station.name}: ${hit?.first ?: "none"}${if (errored) " (error)" else ""}")
            }
            post(id, bitmap)
        }
    }

    private val waiting = HashMap<String, ArrayList<Pair<ImageView, TextView>>>()

    private fun post(id: String, bitmap: Bitmap?) {
        main.post {
            if (bitmap != null) bitmaps.put(id, bitmap)
            pending.remove(id)
            waiting.remove(id)?.forEach { (image, letter) -> if (image.tag == id) show(image, letter, bitmap) }
        }
    }

    /** A favourite keeps the address found, so the notification shows the logo too. */
    private fun keepForFavorite(station: Station, url: String) {
        Favorites.byId(station.id)?.let { if (it.logo != url) Favorites.update(it.copy(logo = url)) }
    }

    private fun scale(b: Bitmap): Bitmap {
        val big = maxOf(b.width, b.height)
        if (big <= SAVE_SIZE) return b
        val f = SAVE_SIZE.toFloat() / big
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
    }

    private fun show(image: ImageView, letter: TextView, bitmap: Bitmap?) {
        image.setImageBitmap(bitmap)
        image.isVisible = bitmap != null
        letter.isVisible = bitmap == null
    }

    /** Try every source in turn. Returns the address and the picture. */
    private fun find(station: Station): Pair<String, Bitmap>? {
        var small: Pair<String, Bitmap>? = null
        val tried = HashSet<String>()
        val size = SAVE_SIZE
        fun attempt(url: String?): Pair<String, Bitmap>? {
            if (url.isNullOrBlank() || !url.startsWith("http") || !tried.add(url)) return null
            val bitmap = runCatching { decode(url, size) }.getOrNull() ?: return null
            val good = minOf(bitmap.width, bitmap.height) >= GOOD_SIZE &&
                bitmap.width <= bitmap.height * 2.2f // Not a wide banner.
            if (good) return url to bitmap
            if (small == null || bitmap.width > small!!.second.width) small = url to bitmap
            return null
        }
        attempt(station.logo)?.let { return it }
        val twins = fromDirectory(station)
        for (url in twins.first) attempt(url)?.let { return it }
        val sites = LinkedHashSet<String>()
        if (station.homepage.startsWith("http")) sites.add(station.homepage)
        sites.addAll(twins.second)
        if (sites.isEmpty()) streamWebsite(station.url)?.let(sites::add)
        for (site in sites) for (url in fromWebsite(site)) attempt(url)?.let { return it }
        for (lang in languages(station.country)) {
            for (url in fromWikipedia(station.name, lang)) attempt(url)?.let { return it }
        }
        for (site in sites) {
            val host = runCatching { URL(site).host }.getOrNull() ?: continue
            attempt("https://www.google.com/s2/favicons?domain=$host&sz=256")?.let { return it }
        }
        return small
    }

    /**
     * Other entries for the same station in the directory (it has many duplicates): their logos,
     * and their websites.
     */
    private fun fromDirectory(station: Station): Pair<List<String>, List<String>> {
        val name = cleanName(station.name)
        if (name.length < 2) return emptyList<String>() to emptyList()
        return try {
            val json = text(
                "https://all.api.radio-browser.info/json/stations/byname/" +
                    URLEncoder.encode(name, "UTF-8").replace("+", "%20") +
                    "?hidebroken=true&order=clickcount&reverse=true&limit=25",
                2 * 1024 * 1024,
            )
            val array = org.json.JSONArray(json)
            val want = plain(name)
            val logos = ArrayList<String>()
            val sites = ArrayList<String>()
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                if (plain(cleanName(o.optString("name"))) != want) continue
                if (station.country.isNotBlank() && o.optString("countrycode").isNotBlank() &&
                    !o.optString("countrycode").equals(station.country, true)) continue
                o.optString("favicon").takeIf { it.startsWith("http") }?.let(logos::add)
                o.optString("homepage").takeIf { it.startsWith("http") }?.let(sites::add)
            }
            logos.distinct() to sites.distinct()
        } catch (e: Exception) {
            Log.w(TAG, "directory ${station.name}: $e")
            lookupError.set(true)
            emptyList<String>() to emptyList()
        }
    }

    /** Streams announce their website in an "icy-url" header; ask without downloading any audio. */
    private fun streamWebsite(stream: String): String? =
        try {
            val c = URL(stream).openConnection() as HttpURLConnection
            c.connectTimeout = 6000
            c.readTimeout = 6000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Icy-MetaData", "1")
            try {
                c.responseCode
                c.getHeaderField("icy-url")?.trim()?.let { if (it.startsWith("http")) it else "http://$it" }
                    ?.takeIf { it.length > 10 }
            } finally {
                c.disconnect()
            }
        } catch (e: Exception) {
            null
        }

    // ---- The station's website ----

    private val linkTag = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val metaTag = Regex("<meta\\b[^>]*>", RegexOption.IGNORE_CASE)

    private fun attr(tag: String, name: String) =
        Regex("\\b$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)

    /** Logo candidates from the homepage, best first. */
    private fun fromWebsite(homepage: String): List<String> {
        if (!homepage.startsWith("http")) return emptyList()
        val base = runCatching { URL(homepage) }.getOrNull() ?: return emptyList()
        val html =
            try {
                text(homepage, 512 * 1024)
            } catch (e: Exception) {
                ""
            }
        val touch = ArrayList<String>()
        val icons = ArrayList<Pair<Int, String>>()
        val shares = ArrayList<String>()
        for (m in linkTag.findAll(html)) {
            val tag = m.value
            val rel = attr(tag, "rel")?.lowercase() ?: continue
            val href = attr(tag, "href") ?: continue
            val abs = runCatching { URL(base, href.replace("&amp;", "&")).toString() }.getOrNull() ?: continue
            when {
                "apple-touch-icon" in rel -> touch.add(abs)
                "icon" in rel -> {
                    val px = attr(tag, "sizes")?.substringBefore('x')?.toIntOrNull() ?: 0
                    icons.add(px to abs)
                }
            }
        }
        for (m in metaTag.findAll(html)) {
            val tag = m.value
            val prop = (attr(tag, "property") ?: attr(tag, "name"))?.lowercase() ?: continue
            if (prop == "og:image" || prop == "twitter:image") attr(tag, "content")?.let {
                runCatching { URL(base, it.replace("&amp;", "&")).toString() }.getOrNull()?.let(shares::add)
            }
        }
        val origin = "${base.protocol}://${base.host}"
        return touch +
            icons.filter { it.first >= GOOD_SIZE }.sortedByDescending { it.first }.map { it.second } +
            listOf("$origin/apple-touch-icon.png") +
            shares +
            icons.filter { it.first < GOOD_SIZE }.map { it.second }
    }

    // ---- Wikipedia ----

    private fun languages(country: String) =
        when (country.uppercase()) {
            "PT", "BR", "AO", "MZ", "CV" -> listOf("pt", "en")
            "ES", "MX", "AR", "CO", "CL", "PE", "VE", "DO", "CU", "UY", "EC" -> listOf("es", "en")
            else -> listOf("en", "pt", "es")
        }

    /** "Canarias Radio (Tenerife) - 104.7 FM" becomes "Canarias Radio". */
    private fun cleanName(name: String) =
        name.replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
            .split(Regex("\\s[-–|·:]\\s"))
            .first()
            // Frequencies only ("FM 90.4", "104.7", "97 FM"), so a name like "Z 101" keeps its number.
            .replace(Regex("(?i)\\b(fm|am)\\s*\\d{2,3}([.,]\\d)?\\b|\\b\\d{2,3}[.,]\\d\\s*(fm|mhz)?\\b|\\b\\d{2,3}\\s*(fm|mhz)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { name.trim() }

    private fun plain(s: String) =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()

    /** The ways a station is written, to search with: "Rádio Comercial" also as "Comercial". */
    private fun spellings(name: String): List<String> {
        val clean = cleanName(name)
        val bare =
            clean.replace(Regex("(?i)\\b(r[aá]dio|radio|emisora|fm|am|online|web)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
        return listOf(clean, bare).filter { it.length >= 2 }.distinct()
    }

    /** Pictures from the best matching articles, best first. */
    private fun fromWikipedia(name: String, lang: String): List<String> {
        val hint = when (lang) { "pt" -> "rádio"; "es" -> "emisora radio"; else -> "radio station" }
        val out = LinkedHashSet<String>()
        for (spelling in spellings(name)) {
            // Every meaningful word of the name has to be in the article's title.
            val words =
                plain(spelling).split(Regex("[^a-z0-9]+")).filter {
                    it.length >= 2 && it !in setOf("radio", "fm", "am", "the", "la", "el", "de", "da", "do", "of")
                }
            if (words.isEmpty()) continue
            for (query in listOf("$spelling $hint", spelling)) {
                val api =
                    "https://$lang.wikipedia.org/w/api.php?action=query&format=json&redirects=1" +
                        "&generator=search&gsrlimit=6&gsrsearch=" + URLEncoder.encode(query, "UTF-8") +
                        "&prop=pageimages&piprop=thumbnail&pithumbsize=320&pilicense=any"
                try {
                    val pages = JSONObject(wikiGet(api)).optJSONObject("query")?.optJSONObject("pages") ?: continue
                    val hits = ArrayList<Pair<Int, String>>()
                    for (id in pages.keys()) {
                        val page = pages.getJSONObject(id)
                        val thumb = page.optJSONObject("thumbnail")?.optString("source") ?: continue
                        if (words.all { it in plain(page.optString("title")) }) hits.add(page.optInt("index", 99) to thumb)
                    }
                    hits.sortedBy { it.first }.forEach { out.add(it.second) }
                    if (out.isNotEmpty()) return out.toList()
                } catch (e: Exception) {
                    Log.w(TAG, "wikipedia $lang $query: $e")
                    lookupError.set(true)
                }
            }
        }
        return out.toList()
    }

    private val pace = Any()
    private var wikiAt = 0L

    /** Wikipedia gets one request every 350 ms, and one more try after "too many requests". */
    private fun wikiGet(url: String): String {
        repeat(2) { attempt ->
            synchronized(pace) {
                val now = System.currentTimeMillis()
                val at = maxOf(now, wikiAt + 350)
                wikiAt = at
                if (at > now) Thread.sleep(at - now)
            }
            try {
                return text(url, 256 * 1024)
            } catch (e: Exception) {
                if (attempt > 0 || "429" !in e.message.orEmpty()) throw e
                Thread.sleep(4000)
            }
        }
        error("unreachable")
    }

    // ---- Network ----

    private fun open(url: String): HttpURLConnection {
        var current = URL(url)
        // Follow redirects ourselves, since http -> https isn't followed automatically.
        repeat(5) {
            val c = current.openConnection() as HttpURLConnection
            c.connectTimeout = 6000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            val code = c.responseCode
            if (code in 300..399) {
                val next = c.getHeaderField("Location") ?: return c
                c.disconnect()
                current = URL(current, next)
            } else return c
        }
        error("Too many redirects")
    }

    private fun bytes(url: String, max: Int): ByteArray {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
            return c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (out.size() < max) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            c.disconnect()
        }
    }

    private fun text(url: String, max: Int) = String(bytes(url, max), Charsets.UTF_8)

    private fun decode(url: String, size: Int): Bitmap? {
        val data = bytes(url, 4 * 1024 * 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
        return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
