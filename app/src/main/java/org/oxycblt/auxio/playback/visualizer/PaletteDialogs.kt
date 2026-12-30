/*
 * Copyright (c) 2026 Auxio Project
 * PaletteDialogs.kt is part of Auxio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.oxycblt.auxio.playback.visualizer

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.R as MR
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.oxycblt.auxio.R
import org.oxycblt.auxio.util.getAttrColorCompat

/** The dialogs around the hand-picked palettes: the collection and the preview of one of them. */
object PaletteDialogs {
    private const val COLUMNS = 6

    /** A circle for every hand-picked palette, filled in once it has been seen. */
    fun showCollection(context: Context) {
        val seen = PaletteCollection.get(context).seen()
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(8), dp(24), 0)
            }
        val hint =
            TextView(context).apply {
                setText(R.string.lbl_palette_hint)
                setTextAppearance(MR.style.TextAppearance_Material3_BodyMedium)
                setPadding(0, dp(8), 0, 0)
            }
        // The hint goes at the top, where it stays in view.
        root.addView(hint)
        fun section(label: Int, presets: List<Preset>) {
            root.addView(
                TextView(context).apply {
                    text =
                        context.getString(
                            R.string.fmt_palette_count,
                            context.getString(label),
                            presets.count { it.id in seen },
                            presets.size,
                        )
                    setTextAppearance(MR.style.TextAppearance_Material3_LabelLarge)
                    setPadding(0, dp(12), 0, dp(8))
                }
            )
            val grid = GridLayout(context).apply { columnCount = COLUMNS }
            for (preset in presets) {
                val found = preset.id in seen
                val dot =
                    View(context).apply {
                        background =
                            if (found) {
                                preset.swatch()
                            } else {
                                GradientDrawable().apply {
                                    shape = GradientDrawable.OVAL
                                    setColor(Color.TRANSPARENT)
                                    setStroke(
                                        dp(1),
                                        context
                                            .getAttrColorCompat(MR.attr.colorOutlineVariant)
                                            .defaultColor,
                                    )
                                }
                            }
                        contentDescription = if (found) preset.name else null
                        setOnClickListener {
                            if (found) {
                                hint.setText(R.string.lbl_palette_hint)
                                showPreview(context, preset)
                            } else {
                                hint.setText(R.string.lbl_palette_unknown)
                            }
                        }
                    }
                grid.addView(
                    dot,
                    GridLayout.LayoutParams().apply {
                        width = dp(40)
                        height = dp(40)
                        setMargins(dp(4), dp(4), dp(4), dp(4))
                    },
                )
            }
            root.addView(grid)
        }
        savedSection(context, root, hint) { dialog?.dismiss() }
        section(R.string.lbl_palettes_rare, Presets.RARE)
        section(R.string.lbl_palettes_legendary, Presets.LEGENDARY)
        section(R.string.lbl_palettes_unique, Presets.UNIQUE)

        dialog =
            MaterialAlertDialogBuilder(context)
                .setTitle(R.string.set_palette_collection)
                .setView(ScrollView(context).apply { addView(root) })
                .setPositiveButton(android.R.string.ok, null)
                .show()
    }

    private var dialog: androidx.appcompat.app.AlertDialog? = null

    /**
     * The user's own palettes: one circle each, a + that saves the colours on screen, and empty
     * slots up to [SavedPalettes.MAX].
     */
    private fun savedSection(
        context: Context,
        root: LinearLayout,
        hint: TextView,
        close: () -> Unit,
    ) {
        val saved = SavedPalettes.get(context).all()
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val outline = context.getAttrColorCompat(MR.attr.colorOutlineVariant).defaultColor
        val accent = context.getAttrColorCompat(androidx.appcompat.R.attr.colorPrimary).defaultColor
        root.addView(
            TextView(context).apply {
                text =
                    context.getString(
                        R.string.fmt_palette_count,
                        context.getString(R.string.lbl_palettes_saved),
                        saved.size,
                        SavedPalettes.MAX,
                    )
                setTextAppearance(MR.style.TextAppearance_Material3_LabelLarge)
                setPadding(0, dp(12), 0, dp(8))
            }
        )
        val grid = GridLayout(context).apply { columnCount = COLUMNS }
        fun add(view: View) =
            grid.addView(
                view,
                GridLayout.LayoutParams().apply {
                    width = dp(40)
                    height = dp(40)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                },
            )
        for (preset in saved) {
            add(
                View(context).apply {
                    background = preset.swatch()
                    contentDescription = preset.name
                    setOnClickListener {
                        close()
                        showPreview(context, preset, offerCollection = true)
                    }
                }
            )
        }
        if (saved.size < SavedPalettes.MAX) {
            add(
                android.widget.ImageView(context).apply {
                    background =
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke(dp(2), accent, dp(4).toFloat(), dp(3).toFloat())
                        }
                    setImageResource(R.drawable.ic_add_24)
                    imageTintList = android.content.res.ColorStateList.valueOf(accent)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                    contentDescription = context.getString(R.string.lbl_save_colors)
                    setOnClickListener {
                        // Hand-picked palettes are already in the collection, and colours that are
                        // already saved don't need a second slot: show those instead of saving.
                        val showing = VisualizerView.showing
                        val (now, nowBanded) = VisualizerView.colorsToSave()
                        val existing =
                            if (showing != null && showing.tier != Tier.SAVED) showing
                            else SavedPalettes.get(context).find(now, nowBanded) ?: showing
                        if (existing != null) {
                            android.widget.Toast.makeText(
                                    context,
                                    context.getString(
                                        if (existing.tier == Tier.SAVED) R.string.fmt_palette_already_saved
                                        else R.string.fmt_palette_in_collection,
                                        existing.name,
                                    ),
                                    android.widget.Toast.LENGTH_LONG,
                                )
                                .show()
                            close()
                            showPreview(context, existing, offerCollection = true)
                            return@setOnClickListener
                        }
                        close()
                        askName(context, null) { name ->
                            val (colors, banded) = VisualizerView.colorsToSave()
                            // Nothing has been drawn yet, so there are no colours to keep.
                            if (colors.any { it != 0 }) {
                                SavedPalettes.get(context).add(name, colors, banded)
                            }
                            showCollection(context)
                        }
                    }
                }
            )
        }
        repeat(SavedPalettes.MAX - saved.size - 1) {
            add(
                View(context).apply {
                    background =
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.TRANSPARENT)
                            setStroke(dp(1), outline)
                        }
                    setOnClickListener { hint.setText(R.string.lbl_save_hint) }
                }
            )
        }
        root.addView(grid)
    }

    /** Ask for a name, starting from [current]. */
    private fun askName(context: Context, current: String?, done: (String) -> Unit) {
        val density = context.resources.displayMetrics.density
        val field =
            android.widget.EditText(context).apply {
                setSingleLine()
                setText(current.orEmpty())
                hint = context.getString(R.string.lbl_palette_name)
                setSelection(text.length)
            }
        val frame =
            FrameLayout(context).apply {
                val pad = (24 * density).toInt()
                setPadding(pad, (8 * density).toInt(), pad, 0)
                addView(field)
            }
        MaterialAlertDialogBuilder(context)
            .setTitle(if (current == null) R.string.lbl_save_colors else R.string.lbl_rename)
            .setView(frame)
            .setPositiveButton(R.string.lbl_save) { _, _ -> done(field.text.toString().trim()) }
            .setNegativeButton(R.string.lbl_cancel, null)
            .show()
    }

    /** Rename or delete a saved palette. */
    private fun editSaved(context: Context, preset: Preset) {
        MaterialAlertDialogBuilder(context)
            .setTitle(preset.name)
            .setItems(
                arrayOf(context.getString(R.string.lbl_rename), context.getString(R.string.lbl_delete))
            ) { _, which ->
                if (which == 0) {
                    askName(context, preset.name) { name ->
                        SavedPalettes.get(context).rename(preset.id, name)
                        showCollection(context)
                    }
                } else {
                    SavedPalettes.get(context).remove(preset.id)
                    showCollection(context)
                }
            }
            .show()
    }

    /**
     * A moving preview of a palette that has been found, with a way to use it right now.
     *
     * @param offerCollection Whether to add a button that opens the collection.
     */
    fun showPreview(context: Context, preset: Preset, offerCollection: Boolean = false) {
        val density = context.resources.displayMetrics.density
        val preview = PalettePreviewView(context).apply { show(preset) }
        val frame =
            FrameLayout(context).apply {
                setPadding((24 * density).toInt(), (12 * density).toInt(), (24 * density).toInt(), 0)
                addView(
                    preview,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        (170 * density).toInt(),
                    ),
                )
            }
        val builder =
            MaterialAlertDialogBuilder(context)
                .setTitle(preset.name)
                .setMessage(
                    when (preset.tier) {
                        Tier.RARE -> R.string.lbl_palettes_rare
                        Tier.LEGENDARY -> R.string.lbl_palettes_legendary
                        Tier.UNIQUE -> R.string.lbl_palettes_unique
                        Tier.SAVED -> R.string.lbl_palettes_saved
                    }
                )
                .setView(frame)
                .setPositiveButton(R.string.lbl_apply_now) { _, _ ->
                    VisualizerView.applyPreset(preset)
                }
                .setNegativeButton(R.string.lbl_apply_session) { _, _ ->
                    VisualizerView.applyPresetForSession(preset)
                }
        if (preset.tier == Tier.SAVED) {
            // Your own palettes: rename or delete instead.
            builder.setNeutralButton(R.string.lbl_edit) { _, _ -> editSaved(context, preset) }
        } else if (offerCollection) {
            builder.setNeutralButton(R.string.lbl_palette_collection_short) { _, _ ->
                showCollection(context)
            }
        }
        builder.show()
    }
}
