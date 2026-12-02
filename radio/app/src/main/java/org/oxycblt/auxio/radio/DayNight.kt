package org.oxycblt.auxio.radio

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.core.os.LocaleListCompat

/**
 * Day or night, chosen with the Noite/Dia tile as in Bingo, and kept. Until then it follows the
 * phone. Also keeps the app in Portuguese (Portugal) whatever the phone's language.
 */
object DayNight {
    private const val KEY = "night"

    fun apply(context: Context) {
        val tags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        if (tags != "pt-PT") AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("pt-PT"))
        val prefs = context.getSharedPreferences("look", Context.MODE_PRIVATE)
        val mode =
            if (!prefs.contains(KEY)) AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else if (prefs.getBoolean(KEY, false)) AppCompatDelegate.MODE_NIGHT_YES
            else AppCompatDelegate.MODE_NIGHT_NO
        if (AppCompatDelegate.getDefaultNightMode() != mode) AppCompatDelegate.setDefaultNightMode(mode)
    }

    fun isNight(context: Context) =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES

    fun toggle(activity: Activity) {
        val night = !isNight(activity)
        activity.getSharedPreferences("look", Context.MODE_PRIVATE).edit { putBoolean(KEY, night) }
        AppCompatDelegate.setDefaultNightMode(
            if (night) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }
}
