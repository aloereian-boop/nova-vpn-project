package com.mitarsom.vpn.ui

import android.app.Activity
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.mitarsom.vpn.BuildConfig
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.databinding.DialogMenuBinding
import com.mitarsom.vpn.databinding.ItemMenuBinding

/**
 * The menu the header emoji opens. The app never had a hamburger button, so the animated sticker
 * beside the app name carries that role and doubles as the theme indicator.
 */
object AppMenu {

    class Actions(
        val servers: () -> Unit,
        val themes: () -> Unit,
        val usage: () -> Unit,
        val channel: () -> Unit,
        val support: () -> Unit,
        val api: () -> Unit,
        val about: () -> Unit
    )

    private class Entry(val asset: String, val label: String, val value: String?, val action: () -> Unit)

    fun show(activity: Activity, actions: Actions) {
        val binding = DialogMenuBinding.inflate(activity.layoutInflater)
        binding.menuVersion.text = "v" + BuildConfig.VERSION_NAME
        runCatching { binding.menuHeaderSticker.setAnimation(Theming.headerSticker(Prefs.theme)) }

        val entries = listOf(
            Entry("emoji_list", activity.getString(R.string.menu_servers), null, actions.servers),
            Entry(
                Theming.headerSticker(Prefs.theme),
                activity.getString(R.string.menu_themes),
                Theming.label(Prefs.theme),
                actions.themes
            ),
            Entry("emoji_vault", activity.getString(R.string.menu_usage), null, actions.usage),
            Entry("emoji_club", activity.getString(R.string.menu_channel), null, actions.channel),
            Entry("emoji_support", activity.getString(R.string.menu_support), null, actions.support),
            Entry("emoji_phone", activity.getString(R.string.menu_api), null, actions.api),
            Entry("emoji_about", activity.getString(R.string.menu_about), null, actions.about)
        )

        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        val inflater = LayoutInflater.from(activity)
        entries.forEach { entry ->
            val row = ItemMenuBinding.inflate(inflater, binding.menuRows, false)
            runCatching { row.menuIcon.setAnimation(entry.asset) }
            row.menuIcon.loop(true)
            row.menuLabel.text = entry.label
            row.menuValue.text = entry.value.orEmpty()
            row.menuValue.visibility = if (entry.value.isNullOrBlank()) android.view.View.GONE else android.view.View.VISIBLE
            row.root.setOnClickListener {
                dialog.dismiss()
                entry.action()
            }
            binding.menuRows.addView(row.root)
        }
        dialog.show()
    }
}
