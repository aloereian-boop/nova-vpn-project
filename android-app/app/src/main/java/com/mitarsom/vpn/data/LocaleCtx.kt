package com.mitarsom.vpn.data

import android.content.Context
import android.content.res.Configuration
import android.view.View
import java.util.Locale

object LocaleCtx {
    /** The UI is Persian by default regardless of the handset locale. */
    fun wrap(base: Context): Context {
        val lang = runCatching { Prefs.lang }.getOrDefault("fa").ifBlank { "fa" }
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        cfg.direction = if (locale.language == "fa") View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        return base.createConfigurationContext(cfg)
    }
}
