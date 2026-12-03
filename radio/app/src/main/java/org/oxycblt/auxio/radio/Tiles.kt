package org.oxycblt.auxio.radio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import java.io.ByteArrayOutputStream

/**
 * Stations have no logos: each gets a tile with its initials in white, like Lemuroid's game tiles,
 * on a colour picked at random from the station's id, so it stays the same every time.
 */
object Tiles {
    private val colors =
        intArrayOf(
            0xFFE53935.toInt(), 0xFFD81B60.toInt(), 0xFF8E24AA.toInt(), 0xFF5E35B1.toInt(),
            0xFF3949AB.toInt(), 0xFF1E88E5.toInt(), 0xFF039BE5.toInt(), 0xFF00897B.toInt(),
            0xFF43A047.toInt(), 0xFF7CB342.toInt(), 0xFFF4511E.toInt(), 0xFFFB8C00.toInt(),
            0xFF6D4C41.toInt(), 0xFF546E7A.toInt(), 0xFFC2185B.toInt(), 0xFF00838F.toInt(),
        )
    private val small = setOf("da", "de", "do", "das", "dos", "e", "a", "o", "the", "la", "el", "of", "y", "di")

    fun color(station: Station): Int = colors[Math.floorMod(station.id.hashCode(), colors.size)]

    /**
     * "Rádio Comercial" → "RC", "Correio da Manhã Rádio" → "CM", "CMR - Correio da Manhã" → "CMR",
     * "RFM" → "RFM", "Cadena 100" → "C100", "Observador" → "O".
     */
    fun initials(name: String): String {
        val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return "?"
        // A name that starts with an abbreviation in capitals uses it.
        val first = words[0]
        if (first.length in 2..4 && first.all { it.isLetter() } && first == first.uppercase()) return first
        if (words.size == 1) return first.take(1).uppercase()
        val big = words.filter { it.lowercase() !in small }.ifEmpty { words }
        // Numbers stay whole.
        return big.take(2).joinToString("") { w -> if (w.all { it.isDigit() }) w.take(3) else w.take(1).uppercase() }
    }

    /** Make [view] the station's tile. */
    fun bind(view: TextView, station: Station) {
        val text = initials(station.name)
        view.text = text
        view.setTextColor(Color.WHITE)
        view.textSize = when (text.length) { 1, 2 -> 18f; 3 -> 15f; else -> 12f }
        val radius = 12f * view.resources.displayMetrics.density
        view.background = GradientDrawable().apply {
            cornerRadius = radius
            setColor(color(station))
        }
    }

    /** The same tile as a PNG, for the notification and lock screen. */
    private val artworks = android.util.LruCache<String, ByteArray>(48)

    fun artwork(station: Station): ByteArray {
        val key = station.id + "|" + station.name
        artworks.get(key)?.let { return it }
        return draw(station).also { artworks.put(key, it) }
    }

    private fun draw(station: Station): ByteArray {
        val size = 256
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = color(station)
        canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 40f, 40f, paint)
        val text = initials(station.name)
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = when (text.length) { 1, 2 -> 112f; 3 -> 88f; else -> 70f }
        canvas.drawText(text, size / 2f, size / 2f - (paint.descent() + paint.ascent()) / 2, paint)
        return ByteArrayOutputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            it.toByteArray()
        }
    }
}
