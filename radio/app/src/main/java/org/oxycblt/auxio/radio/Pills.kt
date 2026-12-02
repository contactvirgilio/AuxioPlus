package org.oxycblt.auxio.radio

import android.content.Context
import android.graphics.drawable.GradientDrawable

/** Futebol's pills: fully round, a pastel fill, or the card colour with a soft ring. */
object Pills {
    fun fill(context: Context, colour: Int) =
        GradientDrawable().apply {
            cornerRadius = 99f * context.resources.displayMetrics.density
            setColor(colour)
        }
}
