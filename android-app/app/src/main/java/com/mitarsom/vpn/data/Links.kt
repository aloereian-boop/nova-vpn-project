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
        "org.potato.messenger",
        "org.telegram.messenger.persian"
    )

    /** Telegram destinations open inside Telegram; the browser is only used for non-Telegram URLs. */
    fun open(context: Context, url: String): Boolean {
        val channel = telegramChannel(url)
        if (channel != null) {
            val deep = Uri.parse("tg://resolve?domain=$channel")
            val web = Uri.parse("https://t.me/$channel")
            val candidates = ArrayList<Intent>()
            candidates.add(Intent(Intent.ACTION_VIEW, deep))
            for (pkg in knownTelegramPackages(context) + TG_PACKAGES) {
                candidates.add(Intent(Intent.ACTION_VIEW, deep).setPackage(pkg))
                candidates.add(Intent(Intent.ACTION_VIEW, web).setPackage(pkg))
            }
            for (intent in candidates) {
                if (runCatching { context.startActivity(intent) }.isSuccess) return true
            }
        }
        val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
        return runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }.isSuccess
    }

    private fun knownTelegramPackages(context: Context): List<String> = runCatching {
        val pm = context.packageManager
        val found = LinkedHashSet<String>()
        for (probe in listOf(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=x")),
                             Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/x")))) {
            pm.queryIntentActivities(probe, 0).forEach { info -> found += info.activityInfo.packageName }
        }
        found.toList()
    }.getOrDefault(emptyList())

    /** Accepts "@mitarsom", "mitarsom", "t.me/mitarsom" and "https://t.me/mitarsom". */
    private fun telegramChannel(url: String): String? {
        val raw = url.trim().trimEnd('/')
        if (raw.isBlank()) return null
        val host = runCatching { Uri.parse(raw).host?.lowercase() }.getOrNull()
        val path = when {
            raw.startsWith("@") -> raw.drop(1)
            raw.startsWith("tg://") -> return null
            host != null && host in TG_HOSTS -> raw.substringAfter(raw.lastIndexOf(host) + host.length).trim('/')
            host == null && !raw.contains('/') -> raw
            else -> return null
        }
        val channel = path.substringAfterLast('/')
        return if (channel.length >= 4 && channel.all { it.isLetterOrDigit() || it == '_' }) channel else null
    }
}
