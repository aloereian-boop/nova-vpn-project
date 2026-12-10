package com.mitarsom.vpn.data

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

object LocaleCtx {
    /** The UI is Persian by default regardless of the handset locale. */
    fun wrap(base: Context): Context {
        val lang = runCatching { Prefs.lang }.getOrDefault("fa").ifBlank { "fa" }
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val cfg = Configuration(base.resources.configuration)
        // Configuration.setLocale already derives layoutDirection from the locale's language.
        cfg.setLocale(locale)
        return base.createConfigurationContext(cfg)
    }
}
