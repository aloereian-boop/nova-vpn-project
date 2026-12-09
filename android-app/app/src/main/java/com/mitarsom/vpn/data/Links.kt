package com.mitarsom.vpn.data

import android.content.Context
import android.content.Intent
import android.net.Uri

object Links {
    /** Telegram links open straight in the Telegram app; anything else falls back to the browser. */
    fun open(context: Context, url: String): Boolean {
        val trimmed = url.trim().trimEnd('/')
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()
        if (host == "t.me" || host == "telegram.me" || host == "telegram.dog") {
            val channel = trimmed.substringAfterLast('/')
            if (channel.isNotBlank() && channel.all { it.isLetterOrDigit() || it == '_' }) {
                val deep = runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=$channel")))
                }
                if (deep.isSuccess) return true
            }
        }
        return runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }.isSuccess
    }
}
