package com.mitarsom.vpn.data

import java.net.InetSocketAddress
import java.net.Socket

/** Handshake time to the server named in a subscription link; no core involved. */
object Ping {
    fun measure(link: String): Long = runCatching {
        val rest = link.substringBefore('#').substringAfter("://", "")
        if (rest.isEmpty()) return@runCatching -1L
        val authority = rest.substringAfterLast('@').substringBefore('/').substringBefore('?')
        val host = authority.substringBeforeLast(':').trim('[', ' ')
        val port = authority.substringAfterLast(':').takeWhile { it.isDigit() }.toIntOrNull() ?: 443
        if (host.isBlank()) return@runCatching -1L
        val started = System.currentTimeMillis()
        Socket().use { it.connect(InetSocketAddress(host, port), 3000) }
        System.currentTimeMillis() - started
    }.getOrDefault(-1L)
}
