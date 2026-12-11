package com.mitarsom.vpn.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import com.mitarsom.vpn.BuildConfig
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.CrashReporter
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.databinding.DialogMenuBinding
import com.mitarsom.vpn.databinding.ItemMenuBinding

/**
 * Contents of the navigation drawer that lives in activity_main (a real DrawerLayout: slide
 * animation, dimmed scrim, left-edge swipe, back button closes it). Items come from the bot's
 * navigation setting when the admin has filled it in, so a label or an order change never needs a
 * new APK; the built-in list is the fallback for a device that never registered.
 */
object AppMenu {

    class Actions(
        val servers: () -> Unit,
        val themes: () -> Unit,
        val usage: () -> Unit,
        val channel: () -> Unit,
        val about: () -> Unit,
        val wheel: () -> Unit = {},
        val test: () -> Unit = {},
        val reload: () -> Unit = {}
    )

    private class Entry(val asset: String, val label: String, val value: String?, val action: () -> Unit)

    /** One animated emoji per known action, so two rows never wear the same face. */
    private val ICONS = mapOf(
        "servers" to "emoji_list.json",
        "themes" to "emoji_diamond.json",
        "usage" to "emoji_vault.json",
        "quota" to "emoji_coin.json",
        "wheel" to "emoji_wheel.json",
        "test" to "emoji_shield.json",
        "channel" to "emoji_club.json",
        "support" to "emoji_support.json",
        "about" to "emoji_about.json",
        "gift" to "emoji_gift.json",
        "phone" to "emoji_phone.json",
        "reload" to "emoji_reload.json"
    )

    /**
     * (Re)builds the header and the rows inside the drawer. Called on every copy refresh so a text
     * the admin just changed in the bot shows up without an app restart. [close] slides the drawer
     * shut before the row's action runs.
     */
    fun bind(activity: Activity, binding: DialogMenuBinding, actions: Actions, close: () -> Unit) {
        runCatching {
            binding.menuVersion.text = "v" + BuildConfig.VERSION_NAME
            binding.menuAppName.text = UiText.strRes("app_name", activity, R.string.app_name)
            // Same admin slot as the home header, so the drawer cannot show a different sticker.
            Stickers.set(binding.menuHeaderSticker,
                UiText.headerAsset(activity, Theming.headerSticker(Prefs.theme)))
            binding.menuHeaderSticker.loop(true)
            binding.menuHeaderSticker.playAnimation()

            val entries = fromBot(activity, actions) ?: builtIn(activity, actions)
            binding.menuRows.removeAllViews()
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
                    close()
                    entry.action()
                }
                binding.menuRows.addView(row.root)
            }
        }.onFailure { CrashReporter.note(activity, "menu bind", it) }
    }

    /** The admin's own text from /api/v1/ui wins, the built-in string is the fallback. */
    private fun label(activity: Activity, key: String, res: Int): String =
        UiText.strRes(if (key.startsWith("menu_")) key else "menu_$key", activity, res)

    private fun builtIn(activity: Activity, a: Actions): List<Entry> = listOf(
        Entry(icon(activity, "servers"), label(activity, "menu_servers", R.string.menu_servers), null, a.servers),
        Entry(
            UiText.lottieAsset(activity, "themes", Theming.headerSticker(Prefs.theme)),
            label(activity, "menu_themes", R.string.menu_themes),
            Theming.label(Prefs.theme),
            a.themes
        ),
        Entry(icon(activity, "usage"), label(activity, "usage", R.string.menu_usage), null, a.usage),
        Entry(icon(activity, "wheel"), label(activity, "bar_volume", R.string.bar_volume), null, a.wheel),
        Entry(icon(activity, "channel"), label(activity, "channel", R.string.menu_channel), null, a.channel),
        Entry(icon(activity, "about"), label(activity, "menu_about", R.string.menu_about), null, a.about),
        Entry(icon(activity, "test"), label(activity, "bar_test", R.string.bar_test), null, a.test),
        Entry(icon(activity, "reload"), label(activity, "menu_reload", R.string.menu_reload), null, a.reload)
    )

    /** Every icon goes through the bot's sticker slots, so a premium emoji can replace any row. */
    private fun icon(activity: Activity, key: String, fallback: String = "emoji_duck.json"): String =
        UiText.lottieAsset(activity, key, ICONS[key] ?: fallback)

    /**
     * `nav_top` / `nav_bottom` hold one "title|target" per line, exactly as the bot's navigation
     * wizard writes it. Unknown app: actions and blank lines are skipped instead of shown dead.
     */
    private fun fromBot(activity: Activity, a: Actions): List<Entry>? {
        val lines = (Prefs.navTop + "\n" + Prefs.navBottom).lines()
            .map { it.trim() }.filter { it.isNotEmpty() && it != "-" }
        if (lines.isEmpty()) return null
        val used = HashSet<String>()
        val entries = ArrayList<Entry>()
        for (line in lines) {
            val title = line.substringBefore("|").trim()
            val target = line.substringAfter("|", "").trim()
            if (title.isEmpty() || target.isEmpty()) continue
            val key = target.removePrefix("app:").trim().lowercase()
            val action: () -> Unit = if (target.startsWith("app:")) {
                appAction(a, key) ?: continue
            } else {
                val url = if (target.startsWith("@") || target.contains("://")) target else "https://t.me/$target"
                { runCatching { if (!Links.open(activity, url)) toast(activity, activity.getString(R.string.adlock_no_app)) } }
            }
            // An override from the bot wins, then the per-action emoji, and a repeat is replaced by
            // the first face nobody has taken yet: the admin asked for one emoji per item, never two.
            var asset = UiText.lottieAsset(activity, key, ICONS[key] ?: "emoji_duck.json")
            if (asset in used) asset = (ICONS.values + "emoji_duck.json").first { it !in used }
            used.add(asset)
            val value = if (key == "themes") Theming.label(Prefs.theme) else null
            entries.add(Entry(asset, UiText.str("menu_$key", title), value, action))
        }
        return entries.ifEmpty { null }
    }

    private fun appAction(a: Actions, key: String): (() -> Unit)? = when (key) {
        "servers", "server" -> a.servers
        "themes", "theme", "emoji" -> a.themes
        "usage", "quota", "traffic" -> a.usage
        "channel" -> a.channel
        "about" -> a.about
        "wheel", "volume", "gift" -> a.wheel
        "test", "speed" -> a.test
        "reload", "refresh", "update" -> a.reload
        else -> null
    }

    private fun toast(activity: Activity, text: String) =
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
