package com.mitarsom.vpn.data

import android.app.Activity
import android.content.Context
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.core.content.ContextCompat
import com.mitarsom.vpn.R

/** Runtime palettes: the bot picks one, every screen applies it before it inflates its layout. */
object Theming {
    val NAMES = listOf("aurora", "sunset", "mint", "grape", "ember")

    fun styleFor(name: String?): Int = when (name?.trim()?.lowercase()) {
        "sunset" -> R.style.Theme_NovaVPN_Sunset
        "mint" -> R.style.Theme_NovaVPN_Mint
        "grape" -> R.style.Theme_NovaVPN_Grape
        "ember" -> R.style.Theme_NovaVPN_Ember
        else -> R.style.Theme_NovaVPN_Aurora
    }

    fun apply(activity: Activity) {
        activity.setTheme(styleFor(Prefs.theme))
    }

    fun attr(ctx: Context, @AttrRes attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        if (!ctx.theme.resolveAttribute(attr, tv, true)) return fallback
        return if (tv.resourceId != 0) ContextCompat.getColor(ctx, tv.resourceId) else tv.data
    }
}
