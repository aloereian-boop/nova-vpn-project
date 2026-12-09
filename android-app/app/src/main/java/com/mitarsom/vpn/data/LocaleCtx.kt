package com.mitarsom.vpn.data

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

object LocaleCtx {
    fun wrap(base: Context): Context {
        val lang = runCatching { Prefs.lang }.getOrDefault("fa").ifBlank { "fa" }
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(locale)
        return base.createConfigurationContext(cfg)
    }
}
