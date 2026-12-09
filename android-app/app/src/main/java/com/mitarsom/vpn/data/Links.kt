package com.mitarsom.vpn.data

import android.content.Context
import android.content.Intent
import android.net.Uri

object Links {
    private val TG_HOSTS = setOf("t.me", "telegram.me", "telegram.dog")
    private val TG_PACKAGES = listOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.telegram.plus",
        "org.telegram.chill",
        "org.nicegram",
        "org.potato.messenger"
    )

    /** Telegram channel/user links go straight into a Telegram app; only other URLs hit the browser. */
    fun open(context: Context, url: String): Boolean {
        val trimmed = url.trim().trimEnd('/')
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
        val channel = if (uri.host?.lowercase() in TG_HOSTS) trimmed.substringAfterLast('/') else ""
        val resolvable = channel.length >= 4 && channel.all { it.isLetterOrDigit() || it == '_' }
        if (resolvable) {
            val deep = Uri.parse("tg://resolve?domain=$channel")
            if (start(context, Intent(Intent.ACTION_VIEW, deep))) return true
            for (pkg in TG_PACKAGES) {
                if (start(context, Intent(Intent.ACTION_VIEW, deep).setPackage(pkg))) return true
                if (start(context, Intent(Intent.ACTION_VIEW, uri).setPackage(pkg))) return true
            }
        }
        return start(context, Intent(Intent.ACTION_VIEW, uri))
    }

    private fun start(context: Context, intent: Intent): Boolean =
        runCatching { context.startActivity(intent) }.isSuccess
}
