package org.oxycblt.auxio.radio

import android.app.Activity
import android.content.DialogInterface
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.oxycblt.auxio.radio.databinding.DialogStationBinding

/** Asks for a stream URL and a name, to add a new favourite or edit an existing one. */
object StationDialog {
    fun show(activity: Activity, existing: Station?) {
        val binding = DialogStationBinding.inflate(activity.layoutInflater)
        existing?.let {
            binding.stationNameInput.setText(it.name)
            binding.stationUrlInput.setText(it.url)
        }
        val dialog =
            MaterialAlertDialogBuilder(activity)
                .setTitle(if (existing == null) R.string.lbl_add_url else R.string.lbl_edit)
                .setView(binding.root)
                .setPositiveButton(R.string.lbl_save, null)
                .setNegativeButton(R.string.lbl_cancel, null)
                .show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val typed = binding.stationUrlInput.text.toString().trim()
            // "radio.pt/live" is fine: it becomes "http://radio.pt/live".
            val url = if (typed.isEmpty()) "" else StreamResolver.fix(typed)
            val host = runCatching { android.net.Uri.parse(url).host }.getOrNull()
            if (url.isEmpty() || host.isNullOrBlank() || '.' !in host) {
                binding.stationUrlLayout.error = activity.getString(R.string.err_url)
                return@setOnClickListener
            }
            val name =
                binding.stationNameInput.text.toString().trim().ifBlank {
                    android.net.Uri.parse(url).host ?: url
                }
            if (existing == null) {
                Favorites.add(Station(Station.newId(), name, url))
            } else {
                Favorites.update(existing.copy(name = name, url = url))
            }
            dialog.dismiss()
        }
    }
}
