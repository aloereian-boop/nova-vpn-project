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
        val target = telegramTarget(url)
        if (target == null) {
            val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
            return runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }.isSuccess
        }
        val (deep, web) = if (target.second != null) {
            "tg://join?invite=${target.second}" to "https://t.me/+${target.second}"
        } else {
            val start = target.third?.let { "&start=${Uri.encode(it)}" }.orEmpty()
            "tg://resolve?domain=${target.first}$start" to
                "https://t.me/${target.first}" + (target.third?.let { "?start=${Uri.encode(it)}" } ?: "")
        }
        val deepUri = Uri.parse(deep)
        val webUri = Uri.parse(web)
        val packages = knownTelegramPackages(context) + TG_PACKAGES
        for (pkg in packages) {
            if (runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, deepUri).setPackage(pkg)) }.isSuccess) return true
        }
        if (runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, deepUri)) }.isSuccess) return true
        // Scoped to Telegram only: an unscoped https://t.me link is what hands the user to a browser.
        for (pkg in knownTelegramPackages(context)) {
            if (runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, webUri).setPackage(pkg)) }.isSuccess) return true
        }
        // Telegram is not installed at all: only then may the browser take over.
        return runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, webUri)) }.isSuccess
    }

    /** Probing the tg:// scheme alone keeps browsers, which also claim https://t.me, out of the list. */
    private fun knownTelegramPackages(context: Context): List<String> = runCatching {
        context.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=x")), 0)
            .map { it.activityInfo.packageName }
            .distinct()
    }.getOrDefault(emptyList())

    /** domain to invite-hash to start-param; null when the url is not a Telegram destination. */
    private data class TgTarget(val first: String, val second: String?, val third: String?)

    /** Accepts "@mitarsom", "mitarsom", "t.me/mitarsom", "https://t.me/bot?start=x" and "t.me/+invite". */
    private fun telegramTarget(url: String): TgTarget? {
        val raw = url.trim().trimEnd('/')
        if (raw.isBlank()) return null
        var path = raw
        var query = ""
        if (raw.startsWith("@")) {
            path = raw.drop(1)
        } else if (raw.startsWith("tg://")) {
            return null
        } else {
            val host = runCatching { Uri.parse(raw).host?.lowercase() }.getOrNull()
            if (host == null) {
                if (raw.contains("/")) return null
            } else if (host !in TG_HOSTS) {
                return null
            }
            if (host != null) {
                val idx = raw.lowercase().indexOf(host)
                if (idx < 0) return null
                path = raw.substring(idx + host.length).trim('/')
            }
        }
        query = path.substringAfter("?", "").also { path = path.substringBefore("?") }
        val start = query.split("&")
            .firstOrNull { it.startsWith("start=") }
            ?.substringAfter("=")
            ?.let { runCatching { Uri.decode(it) }.getOrDefault(it) }
            ?.takeIf { it.isNotBlank() }
        if (path.startsWith("+")) {
            val hash = path.drop(1)
            return if (hash.length >= 5 && hash.all { it.isLetterOrDigit() || it == '-' || it == '_' })
                TgTarget("", hash, null) else null
        }
        val segments = path.split("/").filter { it.isNotBlank() }
        if (segments.isEmpty() || segments.size > 2) return null
        val domain = if (segments.size == 2 && segments[0] == "s") segments[1] else segments.last()
        if (domain in setOf("joinchat", "share", "addlist", "proxy", "socks")) return null
        if (domain.contains("+")) return null
        return if (domain.length >= 4 && (domain[0].isLetter() || domain[0].isDigit()) &&
            domain.all { it.isLetterOrDigit() || it == '_' }
        ) TgTarget(domain, null, start) else null
    }
}
