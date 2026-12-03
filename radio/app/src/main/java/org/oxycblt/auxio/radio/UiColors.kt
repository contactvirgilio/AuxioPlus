package org.oxycblt.auxio.radio

import android.content.Context

/**
 * The page's colours, looked up once when the page is made. Looking them up again on every redraw
 * picked up the day colours at night after the full screen visualizer closed (owner's screenshots,
 * 2026-12-03); a page made in one mode keeps that mode's colours until it is made again.
 */
class UiColors(context: Context) {
    val card = context.getColor(R.color.card)
    val pink = context.getColor(R.color.pink)
    val onPink = context.getColor(R.color.on_pink)
    val ink = context.getColor(R.color.ink)
    val inkSoft = context.getColor(R.color.ink_soft)
    val night = DayNight.isNight(context)
}
