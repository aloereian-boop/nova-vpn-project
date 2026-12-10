package com.mitarsom.vpn.data

import android.content.Context
import android.content.Intent
import android.net.Uri

object Links {
    private val TG_HOSTS = setOf("t.me", "telegram.me", "telegram.dog")
    private val TG_PACKAGES = listOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.telegram.messenger.tablet",
        "org.telegram.messenger.persian",
        "org.telegram.plus",
        "org.telegram.chill",
        "org.nicegram",
        "org.potato.messenger"
    )

    /**
     * Anything pointing at Telegram is handed to a Telegram client and never to a browser.
     * Returns false only when nothing on the device can take the link.
     */
    fun open(context: Context, url: String): Boolean {
        val raw = url.trim()
        if (raw.isBlank()) return false
        if (raw.startsWith("tg://")) {
            val self = Uri.parse(raw)
            return startTelegram(context, self, self)
        }
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        val host = runCatching { uri.host?.lowercase() }.getOrNull()
        val telegram = (host != null && host in TG_HOSTS) || raw.startsWith("@")
        if (!telegram) return start(context, Intent(Intent.ACTION_VIEW, uri))

        val target = telegramTarget(raw)
        val domain = target?.first?.takeIf { it.isNotBlank() }
        val invite = target?.second?.takeIf { it.isNotBlank() }
        val startParam = target?.third?.takeIf { it.isNotBlank() }
        val deep = when {
            invite != null -> Uri.parse("tg://join?invite=$invite")
            domain != null -> Uri.parse(
                "tg://resolve?domain=$domain" + (startParam?.let { "&start=${Uri.encode(it)}" } ?: "")
            )
            else -> null
        }
        // Telegram verifies https://t.me/* for its own package, so the original url is a valid
        // fallback for paths tg:// cannot express (joinchat, addlist, proxy, news, share).
        val web = Uri.parse(if (raw.startsWith("@")) "https://t.me/${raw.drop(1)}" else ensureScheme(raw))
        return startTelegram(context, deep, web)
    }

    /** Last resort for a link the user explicitly wants outside Telegram. */
    fun openBrowser(context: Context, url: String): Boolean =
        start(context, Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    /**
     * Order matters: package-scoped tg:// first, then package-scoped https. An unscoped https://t.me
     * intent is what Android used to hand to Chrome, so it is tried only when no Telegram client
     * claims the link at all.
     */
    private fun startTelegram(context: Context, deep: Uri?, web: Uri?): Boolean {
        val packages = knownTelegramPackages(context) + TG_PACKAGES
        if (deep != null) {
            for (pkg in packages) if (start(context, Intent(Intent.ACTION_VIEW, deep).setPackage(pkg))) return true
            if (start(context, Intent(Intent.ACTION_VIEW, deep))) return true
        }
        if (web != null) {
            for (pkg in packages) if (start(context, Intent(Intent.ACTION_VIEW, web).setPackage(pkg))) return true
            return start(context, Intent(Intent.ACTION_VIEW, web))
        }
        return false
    }

    private fun start(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess

    private fun ensureScheme(url: String): String =
        if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"

    /** Probing the tg:// scheme alone keeps browsers, which also claim https://t.me, out of the list. */
    private fun knownTelegramPackages(context: Context): List<String> = runCatching {
        context.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=x")), 0)
            .map { it.activityInfo.packageName }
            .distinct()
    }.getOrDefault(emptyList())

    /** domain to invite-hash to start-param; null when the url is not a Telegram destination. */
    private data class TgTarget(val first: String?, val second: String?, val third: String?)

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
                TgTarget(null, hash, null) else null
        }
        val segments = path.split("/").filter { it.isNotBlank() }
        if (segments.isEmpty() || segments.size > 2) return null
        val domain = if (segments.size == 2 && segments[0] == "s") segments[1] else segments.last()
        if (domain in setOf("joinchat", "share", "addlist", "proxy", "socks", "k")) {
            val hash = segments.getOrNull(1) ?: return null
            return if (hash.length >= 5 && hash.all { it.isLetterOrDigit() || it == '-' || it == '_' })
                TgTarget(null, hash.trimStart('+'), null) else null
        }
        if (domain.contains("+")) return null
        return if (domain.length >= 4 && (domain[0].isLetter() || domain[0].isDigit()) &&
            domain.all { it.isLetterOrDigit() || it == '_' }
        ) TgTarget(domain, null, start) else null
    }
}
