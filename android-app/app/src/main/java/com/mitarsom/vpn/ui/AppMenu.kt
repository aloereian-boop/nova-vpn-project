package com.mitarsom.vpn.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import androidx.appcompat.app.AlertDialog
import com.mitarsom.vpn.BuildConfig
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.CrashReporter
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
        val about: () -> Unit
    )

    private class Entry(val asset: String, val label: String, val value: String?, val action: () -> Unit)

    /**
     * Slides the panel in from the left edge and pins it there, the way a navigation drawer does.
     * Gravity.LEFT is absolute on purpose: the app is RTL, so START would open it on the right.
     */
    private fun drawerify(dialog: AlertDialog, activity: Activity) {
        val window = dialog.window ?: return
        window.setWindowAnimations(R.style.MenuDrawerWindow)
        val density = activity.resources.displayMetrics.density
        val width = (activity.resources.displayMetrics.widthPixels * 0.86f)
            .toInt()
            .coerceAtMost((330 * density).toInt())
        window.setLayout(width, android.view.WindowManager.LayoutParams.MATCH_PARENT)
        window.setGravity(android.view.Gravity.LEFT or android.view.Gravity.FILL_VERTICAL)
    }

    fun show(activity: Activity, actions: Actions) {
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
            Entry("emoji_about", activity.getString(R.string.menu_about), null, actions.about)
        )

        val styled = runCatching { rich(activity, entries) }
            .onFailure { CrashReporter.note(activity, "menu layout", it) }
            .getOrNull()

        if (styled != null) {
            runCatching { styled.show() }.onFailure {
                CrashReporter.note(activity, "menu show", it)
                plain(activity, entries)
            }
            return
        }
        // The animated list could not be built: a boring dialog still keeps every action reachable.
        plain(activity, entries)
    }

    private fun rich(activity: Activity, entries: List<Entry>): AlertDialog {
        val binding = DialogMenuBinding.inflate(activity.layoutInflater)
        binding.menuVersion.text = "v" + BuildConfig.VERSION_NAME
        Stickers.set(binding.menuHeaderSticker, Theming.headerSticker(Prefs.theme))
        binding.menuHeaderSticker.loop(true)
        binding.menuHeaderSticker.playAnimation()

        val dialog = AlertDialog.Builder(activity).setView(binding.root).create()
        drawerify(dialog, activity)
        val inflater = LayoutInflater.from(activity)
        entries.forEach { entry ->
            val row = ItemMenuBinding.inflate(inflater, binding.menuRows, false)
            Stickers.set(row.menuIcon, entry.asset)
            row.menuIcon.loop(true)
            row.menuIcon.playAnimation()
            row.menuLabel.text = entry.label
            row.menuValue.text = entry.value.orEmpty()
            row.menuValue.visibility = if (entry.value.isNullOrBlank()) View.GONE else View.VISIBLE
            row.root.setOnClickListener {
                dialog.dismiss()
                entry.action()
            }
            binding.menuRows.addView(row.root)
        }
        return dialog
    }

    private fun plain(activity: Activity, entries: List<Entry>) {
        runCatching {
            val labels = entries.map { e ->
                if (e.value.isNullOrBlank()) e.label else "${e.label} · ${e.value}"
            }.toTypedArray()
            val dialog = AlertDialog.Builder(activity)
                .setItems(labels) { d, i -> d.dismiss(); entries[i].action() }
                .create()
            drawerify(dialog, activity)
            dialog.show()
        }.onFailure { CrashReporter.note(activity, "menu plain", it) }
    }
}
