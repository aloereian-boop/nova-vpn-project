package com.mitarsom.vpn.data

import android.app.Activity
import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import com.mitarsom.vpn.R

/** Runtime palettes: the bot picks one, every screen applies it before it inflates its layout. */
object Theming {

    /** Every palette the app can render, in the order the picker shows them. */
    val NAMES = listOf(
        "aurora", "slate", "orchid", "ruby", "amber", "lemon", "emerald", "azure", "violet",
        "sunset", "mint", "grape", "ember"
    )

    /** Emoji sticker that represents each palette in the picker and in the header. */
    val EMOJI = mapOf(
        "aurora" to "theme_009.json",
        "slate" to "theme_001.json",
        "orchid" to "theme_002.json",
        "ruby" to "theme_003.json",
        "amber" to "theme_004.json",
        "lemon" to "theme_005.json",
        "emerald" to "theme_006.json",
        "azure" to "theme_007.json",
        "violet" to "theme_008.json",
        "sunset" to "theme_010.json",
        "mint" to "theme_011.json",
        "grape" to "theme_012.json",
        "ember" to "theme_013.json"
    )

    /** Persian labels, since the app ships fa-first. */
    val LABELS = mapOf(
        "aurora" to "شفقی",
        "slate" to "سنگی",
        "orchid" to "ارکیده",
        "ruby" to "یاقوت",
        "amber" to "کهربا",
        "lemon" to "لیمویی",
        "emerald" to "زمردین",
        "azure" to "لاجورد",
        "violet" to "بنفش",
        "sunset" to "غروب",
        "mint" to "نعنایی",
        "grape" to "انگوری",
        "ember" to "آتشین"
    )

    /** Asset used for the header sticker: the active palette's emoji when it has one. */
    fun headerSticker(name: String?): String = EMOJI[normalize(name)] ?: "sticker.json"

    fun label(name: String?): String = LABELS[normalize(name)] ?: normalize(name) ?: "aurora"

    fun normalize(name: String?): String? = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    fun styleFor(name: String?): Int = when (normalize(name)) {
        "sunset" -> R.style.Theme_NovaVPN_Sunset
        "mint" -> R.style.Theme_NovaVPN_Mint
        "grape" -> R.style.Theme_NovaVPN_Grape
        "ember" -> R.style.Theme_NovaVPN_Ember
        "slate" -> R.style.Theme_NovaVPN_Slate
        "orchid" -> R.style.Theme_NovaVPN_Orchid
        "ruby" -> R.style.Theme_NovaVPN_Ruby
        "amber" -> R.style.Theme_NovaVPN_Amber
        "lemon" -> R.style.Theme_NovaVPN_Lemon
        "emerald" -> R.style.Theme_NovaVPN_Emerald
        "azure" -> R.style.Theme_NovaVPN_Azure
        "violet" -> R.style.Theme_NovaVPN_Violet
        else -> R.style.Theme_NovaVPN_Aurora
    }

    fun apply(activity: Activity) {
        activity.setTheme(styleFor(Prefs.theme))
    }

    /**
     * Tints the status and navigation bars with the palette's own background. Android paints a
     * translucent scrim over both unless contrast enforcement is switched off, and that scrim is
     * what made the top and bottom of every screen a different colour from the app's gradient.
     */
    fun paintBars(activity: Activity) {
        val window = activity.window
        val top = attr(activity, R.attr.appBgTop, ContextCompat.getColor(activity, R.color.bg_top))
        val bottom = attr(activity, R.attr.appBgBottom, ContextCompat.getColor(activity, R.color.bg_bottom))
        runCatching {
            window.statusBarColor = top
            window.navigationBarColor = bottom
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            runCatching { window.isNavigationBarContrastEnforced = false }
            runCatching { window.isStatusBarContrastEnforced = false }
        }
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        runCatching {
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        }
    }

    fun attr(ctx: Context, @AttrRes attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!ctx.theme.resolveAttribute(attr, tv, true)) return fallback
        return if (tv.resourceId != 0) ContextCompat.getColor(ctx, tv.resourceId) else tv.data
    }
}
