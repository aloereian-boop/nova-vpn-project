package com.mitarsom.vpn.vpn

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.URI
import java.net.URLDecoder

object V2rayConfigBuilder {

    fun build(link: String): String {
        val trimmed = link.trim()
        if (trimmed.startsWith("{")) return trimmed // already JSON
        return when {
            trimmed.startsWith("vmess://", true) -> fromVmess(trimmed)
            trimmed.startsWith("vless://", true) -> fromVless(trimmed)
            trimmed.startsWith("trojan://", true) -> fromTrojan(trimmed)
            trimmed.startsWith("ss://", true) -> fromShadowsocks(trimmed)
            else -> throw IllegalArgumentException("Unsupported config format")
        }
    }

    private fun fromVmess(link: String): String {
        val b64 = link.removePrefix("vmess://").trim()
        val json = String(Base64.decode(padB64(b64), Base64.DEFAULT))
        val obj = Gson().fromJson(json, JsonObject::class.java)
        val add = obj.str("add")
        val port = obj.str("port").toIntOrNull() ?: 443
        val id = obj.str("id")
        val aid = obj.str("aid").toIntOrNull() ?: 0
        val net = obj.str("net").ifBlank { "tcp" }
        val type = obj.str("type").ifBlank { "none" }
        val host = obj.str("host")
        val path = obj.str("path").ifBlank { "/" }
        val tls = obj.str("tls") // "tls" or ""
        val sni = obj.str("sni").ifBlank { host.ifBlank { add } }
        val sec = obj.str("scy").ifBlank { "auto" }

        val vnext = JsonObject().apply {
            addProperty("address", add)
            addProperty("port", port)
            add("users", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("id", id)
                    addProperty("alterId", aid)
                    addProperty("security", sec)
                    addProperty("level", 8)
                })
            })
        }
        val outbound = JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "vmess")
            add("settings", JsonObject().apply { add("vnext", JsonArray().apply { add(vnext) }) })
            add("streamSettings", streamSettings(net, type, host, path, tls, sni, null))
            add("mux", JsonObject().apply { addProperty("enabled", false) })
        }
        return baseConfig(outbound)
    }

    private fun fromVless(link: String): String {
        val uri = parseUri(link)
        val params = uri.params
        val address = uri.host
        val port = uri.port
        val uuid = uri.user
        val flow = params["flow"] ?: ""
        val security = params["security"] ?: ""
        val sni = params["sni"] ?: params["host"] ?: address
        val fp = params["fp"] ?: ""
        val pbk = params["pbk"] ?: ""
        val sid = params["sid"] ?: ""
        val spx = params["spx"] ?: ""
        val net = params["type"] ?: params["net"] ?: "tcp"
        val headerType = params["headerType"] ?: "none"
        val host = params["host"] ?: ""
        val path = params["path"] ?: "/"
        val alpn = params["alpn"] ?: ""

        val user = JsonObject().apply {
            addProperty("id", uuid)
            addProperty("encryption", params["encryption"] ?: "none")
            addProperty("level", 8)
            if (flow.isNotBlank()) addProperty("flow", flow)
        }
        val vnext = JsonObject().apply {
            addProperty("address", address)
            addProperty("port", port)
            add("users", JsonArray().apply { add(user) })
        }
        val outbound = JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "vless")
            add("settings", JsonObject().apply { add("vnext", JsonArray().apply { add(vnext) }) })
            add("streamSettings", streamSettings(net, headerType, host, path, security, sni, alpn, fp, pbk, sid, spx))
            add("mux", JsonObject().apply { addProperty("enabled", false) })
        }
        return baseConfig(outbound)
    }

    private fun fromTrojan(link: String): String {
        val uri = parseUri(link)
        val params = uri.params
        val address = uri.host
        val port = uri.port
        val password = uri.user
        val security = params["security"] ?: "tls"
        val sni = params["sni"] ?: params["host"] ?: address
        val net = params["type"] ?: params["net"] ?: "tcp"
        val headerType = params["headerType"] ?: "none"
        val host = params["host"] ?: ""
        val path = params["path"] ?: "/"
        val alpn = params["alpn"] ?: ""
        val fp = params["fp"] ?: ""

        val server = JsonObject().apply {
            addProperty("address", address)
            addProperty("port", port)
            addProperty("password", password)
            addProperty("level", 8)
        }
        val outbound = JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "trojan")
            add("settings", JsonObject().apply { add("servers", JsonArray().apply { add(server) }) })
            add("streamSettings", streamSettings(net, headerType, host, path, security, sni, alpn, fp, null, null, null))
            add("mux", JsonObject().apply { addProperty("enabled", false) })
        }
        return baseConfig(outbound)
    }

    private fun fromShadowsocks(link: String): String {
        // ss://base64(method:password)@host:port#name  OR ss://method:password@host:port
        var rest = link.removePrefix("ss://").trim()
        val nameSplit = rest.split("#", limit = 2)
        rest = nameSplit[0]
        var method = ""
        var password = ""
        var host = ""
        var port = 443
        if (rest.contains("@")) {
            val parts = rest.split("@", limit = 2)
            val userInfo = tryDecode(parts[0])
            val mp = userInfo.split(":", limit = 2)
            method = mp.getOrElse(0) { "aes-256-gcm" }
            password = mp.getOrElse(1) { "" }
            val hostPort = parts[1].split("/")[0].split("?")[0]
            host = hostPort.substringBeforeLast(":")
            port = hostPort.substringAfterLast(":").toIntOrNull() ?: 443
        } else {
            val decoded = tryDecode(rest.split("?")[0])
            // method:password@host:port
            val at = decoded.lastIndexOf("@")
            val mp = decoded.substring(0, at).split(":", limit = 2)
            method = mp.getOrElse(0) { "aes-256-gcm" }
            password = mp.getOrElse(1) { "" }
            val hostPort = decoded.substring(at + 1)
            host = hostPort.substringBeforeLast(":")
            port = hostPort.substringAfterLast(":").toIntOrNull() ?: 443
        }
        val server = JsonObject().apply {
            addProperty("address", host)
            addProperty("port", port)
            addProperty("method", method)
            addProperty("password", password)
            addProperty("level", 8)
        }
        val outbound = JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "shadowsocks")
            add("settings", JsonObject().apply { add("servers", JsonArray().apply { add(server) }) })
            add("streamSettings", JsonObject().apply { addProperty("network", "tcp") })
            add("mux", JsonObject().apply { addProperty("enabled", false) })
        }
        return baseConfig(outbound)
    }

    fun withoutGeoRules(configJson: String): String {
        return try {
            val root = Gson().fromJson(configJson, JsonObject::class.java) ?: return configJson
            val routing = root.getAsJsonObject("routing") ?: return configJson
            val rules = routing.getAsJsonArray("rules") ?: return configJson
            val kept = JsonArray()
            rules.forEach { el ->
                val rule = el.asJsonObject
                val usesGeo = rule.has("geoip") || rule.has("geosite")
                if (!usesGeo) kept.add(rule)
            }
            routing.add("rules", kept)
            Gson().toJson(root)
        } catch (_: Throwable) {
            configJson
        }
    }

    private fun baseConfig(proxyOutbound: JsonObject): String {
        val root = JsonObject()
        root.add("log", JsonObject().apply { addProperty("loglevel", "warning") })
        root.add("stats", JsonObject())
        root.add("policy", JsonObject().apply {
            add("system", JsonObject().apply {
                addProperty("statsOutboundUplink", true)
                addProperty("statsOutboundDownlink", true)
            })
        })
        root.add("dns", JsonObject().apply {
            add("servers", JsonArray().apply {
                add("1.1.1.1"); add("8.8.8.8")
            })
        })
        root.add("inbounds", JsonArray().apply {
            // The core reads the TUN descriptor from the xray.tun.fd env var that startLoop sets,
            // but only while building a "tun" inbound. With socks alone the core reports running
            // while nothing ever drains the TUN, so the VPN connects and passes no traffic.
            add(JsonObject().apply {
                addProperty("tag", "tun")
                addProperty("protocol", "tun")
                add("settings", JsonObject().apply {
                    // An empty name makes the core pick one by enumerating interfaces over netlink,
                    // which Android denies to apps ("netlinkrib: permission denied"). Any name skips it.
                    addProperty("name", "tun0")
                    addProperty("mtu", 1500)
                    addProperty("userLevel", 0)
                })
                add("sniffing", JsonObject().apply {
                    addProperty("enabled", true)
                    add("destOverride", JsonArray().apply { add("http"); add("tls"); add("quic") })
                })
            })
            add(JsonObject().apply {
                addProperty("tag", "socks")
                addProperty("port", 10808)
                addProperty("listen", "127.0.0.1")
                addProperty("protocol", "socks")
                add("settings", JsonObject().apply {
                    addProperty("auth", "noauth")
                    addProperty("udp", true)
                })
                add("sniffing", JsonObject().apply {
                    addProperty("enabled", true)
                    add("destOverride", JsonArray().apply { add("http"); add("tls"); add("quic") })
                })
            })
        })
        root.add("outbounds", JsonArray().apply {
            add(proxyOutbound)
            add(JsonObject().apply {
                addProperty("tag", "direct")
                addProperty("protocol", "freedom")
            })
            add(JsonObject().apply {
                addProperty("tag", "block")
                addProperty("protocol", "blackhole")
            })
        })
        root.add("routing", JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            add("rules", JsonArray())
        })
        return Gson().toJson(root)
    }

    private fun streamSettings(
        net: String, headerType: String, host: String, path: String,
        security: String?, sni: String, alpn: String? = null,
        fp: String? = null, pbk: String? = null, sid: String? = null, spx: String? = null
    ): JsonObject {
        val ss = JsonObject()
        ss.addProperty("network", net.ifBlank { "tcp" })
        val sec = (security ?: "").lowercase()
        ss.addProperty("security", if (sec == "tls" || sec == "reality") sec else "none")

        if (sec == "tls") {
            ss.add("tlsSettings", JsonObject().apply {
                addProperty("serverName", sni)
                addProperty("allowInsecure", false)
                if (!alpn.isNullOrBlank()) add("alpn", JsonArray().apply { alpn.split(",").forEach { add(it.trim()) } })
                if (!fp.isNullOrBlank()) addProperty("fingerprint", fp)
            })
        } else if (sec == "reality") {
            ss.add("realitySettings", JsonObject().apply {
                addProperty("serverName", sni)
                if (!fp.isNullOrBlank()) addProperty("fingerprint", fp)
                if (!pbk.isNullOrBlank()) addProperty("publicKey", pbk)
                if (!sid.isNullOrBlank()) addProperty("shortId", sid)
                if (!spx.isNullOrBlank()) addProperty("spiderX", spx)
            })
        }

        when (net.lowercase()) {
            "ws" -> ss.add("wsSettings", JsonObject().apply {
                addProperty("path", path.ifBlank { "/" })
                if (host.isNotBlank()) add("headers", JsonObject().apply { addProperty("Host", host) })
            })
            "grpc" -> ss.add("grpcSettings", JsonObject().apply {
                addProperty("serviceName", path.ifBlank { "" })
                addProperty("multiMode", false)
            })
            "h2", "http" -> ss.add("httpSettings", JsonObject().apply {
                if (host.isNotBlank()) add("host", JsonArray().apply { host.split(",").forEach { add(it.trim()) } })
                addProperty("path", path.ifBlank { "/" })
            })
            "tcp" -> if (headerType == "http") {
                ss.add("tcpSettings", JsonObject().apply {
                    add("header", JsonObject().apply {
                        addProperty("type", "http")
                        add("request", JsonObject().apply {
                            addProperty("version", "1.1")
                            addProperty("method", "GET")
                            add("path", JsonArray().apply { add(path.ifBlank { "/" }) })
                            add("headers", JsonObject().apply {
                                add("Host", JsonArray().apply { (if (host.isBlank()) listOf("") else host.split(",")).forEach { add(it.trim()) } })
                                add("User-Agent", JsonArray().apply { add("Mozilla/5.0") })
                                add("Accept-Encoding", JsonArray().apply { add("gzip, deflate") })
                                add("Connection", JsonArray().apply { add("keep-alive") })
                            })
                        })
                    })
                })
            }
        }
        return ss
    }

    private data class ParsedUri(val user: String, val host: String, val port: Int, val params: Map<String, String>, val fragment: String)

    private fun parseUri(link: String): ParsedUri {
        // scheme://user@host:port?params#fragment
        val noScheme = link.substringAfter("://")
        val fragSplit = noScheme.split("#", limit = 2)
        val beforeFrag = fragSplit[0]
        val fragment = if (fragSplit.size > 1) urlDecode(fragSplit[1]) else ""
        val qSplit = beforeFrag.split("?", limit = 2)
        val main = qSplit[0]
        val query = if (qSplit.size > 1) qSplit[1] else ""
        val at = main.lastIndexOf("@")
        val user = if (at >= 0) urlDecode(main.substring(0, at)) else ""
        val hostPort = if (at >= 0) main.substring(at + 1) else main
        val host = hostPort.substringBeforeLast(":").trim('[', ']')
        val port = hostPort.substringAfterLast(":").split("/")[0].toIntOrNull() ?: 443
        val params = mutableMapOf<String, String>()
        if (query.isNotBlank()) {
            query.split("&").forEach { kv ->
                val k = kv.substringBefore("=")
                val v = kv.substringAfter("=", "")
                if (k.isNotBlank()) params[k] = urlDecode(v)
            }
        }
        return ParsedUri(user, host, port, params, fragment)
    }

    private fun urlDecode(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun tryDecode(s: String): String {
        return try { String(Base64.decode(padB64(s), Base64.URL_SAFE or Base64.NO_WRAP)) }
        catch (_: Exception) {
            try { String(Base64.decode(padB64(s), Base64.DEFAULT)) } catch (_: Exception) { s }
        }
    }

    private fun padB64(s: String): String {
        var t = s.trim().replace('-', '+').replace('_', '/').replace("\n","").replace("\r","")
        val rem = t.length % 4
        if (rem > 0) t += "=".repeat(4 - rem)
        return t
    }

    private fun JsonObject.str(key: String): String {
        val el = this.get(key) ?: return ""
        return try { if (el.isJsonNull) "" else el.asString } catch (_: Exception) { el.toString().trim('"') }
    }
}
