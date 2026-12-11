package com.mitarsom.vpn.data

import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.mitarsom.vpn.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

object ApiClient {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * Routes tried in order: the last one that worked, then the TLS domain, then the same host and
     * the bare IP over plain HTTP. Some Iranian operators filter the TLS handshake or poison the
     * DNS answer while plain HTTP still passes, so a single hard-coded https URL left those phones
     * without servers or updates until they connected a VPN - the very thing the app is for.
     */
    private val FALLBACK_BASES = listOf("http://api.ayande.fun", "http://82.47.161.43")

    private fun candidates(): List<String> {
        val out = LinkedHashSet<String>()
        fun add(raw: String) {
            val t = raw.trim().trimEnd('/')
            if (t.isNotBlank()) out.add(t)
        }
        add(Prefs.apiBaseUrl)
        add(BuildConfig.API_BASE_URL)
        FALLBACK_BASES.forEach(::add)
        return out.toList()
    }

    /**
     * One call, retried on the next route only when the route itself failed (timeout, DNS, TLS,
     * 5xx). A 4xx means the server heard us and refused, so the other routes would refuse too and
     * retrying a POST like register/usage would only duplicate its side effects. The working route
     * is remembered, so the common case stays a single request.
     */
    private fun request(path: String, payload: String?): Pair<Boolean, String> {
        var last: Pair<Boolean, String> = false to ""
        for (b in candidates()) {
            try {
                val rb = Request.Builder()
                    .url("$b$path")
                    .addHeader("X-Device-Id", Prefs.deviceId)
                    .addHeader("X-API-Secret", BuildConfig.API_SECRET)
                    .addHeader("bypass-tunnel-reminder", "true")
                if (payload != null) rb.post(payload.toRequestBody(jsonType)) else rb.get()
                client.newCall(rb.build()).execute().use { resp ->
                    val body = resp.body?.string() ?: ""
                    if (resp.isSuccessful) {
                        if (Prefs.apiBaseUrl != b) Prefs.apiBaseUrl = b
                        return true to body
                    }
                    last = false to body
                    if (resp.code in 400..499) return last
                }
            } catch (e: Exception) {
                Log.w("ApiClient", "route $b failed: ${e.javaClass.simpleName}")
                last = false to (e.message ?: e.javaClass.simpleName)
            }
        }
        return last
    }

    private fun get(path: String): Pair<Boolean, String> = request(path, null)

    private fun post(path: String, map: Map<String, Any?>): Pair<Boolean, String> =
        request(path, gson.toJson(map))

    /** Hands a crash or note to the bot. A report that cannot be sent must never mask the bug. */
    fun reportCrash(kind: String, text: String): Boolean = runCatching {
        post("/api/v1/crash", mapOf("kind" to kind, "stack" to text)).first
    }.getOrDefault(false)

    fun register(ctx: android.content.Context): Result<Map<String, Any>> = runCatching {
        val info = runCatching { DeviceInfo.collect(ctx) }.getOrDefault(emptyMap())
        val fp = Prefs.fingerprint.ifBlank {
            runCatching { DeviceInfo.fingerprint(ctx) }.getOrDefault("").also { Prefs.fingerprint = it }
        }
        val (ok, body) = post(
            "/api/v1/register",
            mapOf(
                "device_id" to Prefs.deviceId,
                "legacy_device_id" to Prefs.legacyDeviceId,
                "lang" to Prefs.lang,
                "fp" to fp,
                "device" to info
            )
        )
        if (!ok) throw RuntimeException("register failed: $body")
        val type = object : TypeToken<Map<String, Any>>() {}.type
        val root: Map<String, Any> = gson.fromJson(body, type)
        val data = (root["data"] as? Map<*, *>)
        val settings = data?.get("settings") as? Map<*, *>
        // The install bonus is decided by the server, from the fingerprint; the app only reports it.
        (data?.get("claim") as? Map<*, *>)?.let { c ->
            Prefs.claimReason = c["reason"]?.toString() ?: ""
            Prefs.claimGb = (c["gb"] as? Number)?.toDouble() ?: 0.0
        }
        // The bot stores "@channel" or a full link; t.me/@name is not a route and lands on a dead page.
        when (val raw = settings?.get("force_join_channel")?.toString()?.trim()) {
            null, "", "-" -> Unit
            else -> {
                val handle = raw.removePrefix("https://").removePrefix("http://")
                    .removePrefix("t.me/").removePrefix("www.t.me/").removePrefix("telegram.me/")
                    .removePrefix("@").trim('/')
                if (handle.isNotBlank()) Prefs.channelUrl = "https://t.me/$handle"
            }
        }
        // A palette the user chose from the emoji menu outranks the bot's default.
        if (!Prefs.themeLocked) {
            settings?.get("app_theme")?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { Prefs.theme = it }
        }
        settings?.get("nav_top")?.toString()?.let { Prefs.navTop = it }
        settings?.get("nav_bottom")?.toString()?.let { Prefs.navBottom = it }
        Prefs.verifyJoin = settings?.get("verify_join")?.toString()?.trim() != "0"
        settings?.get("bot_username")?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { Prefs.botUsername = it }
        // Titles the admin writes himself; an empty value from the bot means "use the built-in text".
        settings?.get("notice_title")?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { Prefs.noticeTitle = it }
        settings?.get("notif_title")?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { Prefs.notifTitle = it }
        // The ad switches in the bot panel were decoration until now: honour them here.
        settings?.get("ad_enabled")?.toString()?.trim()?.let { Prefs.adEnabled = it != "0" }
        settings?.get("notif_ad_enabled")?.toString()?.trim()?.let { Prefs.notifAdEnabled = it != "0" }
        settings?.get("top_banner_enabled")?.toString()?.trim()?.let { Prefs.topBannerEnabled = it != "0" }
        settings?.get("connect_ad_enabled")?.toString()?.trim()?.let { Prefs.connectAdEnabled = it != "0" }
        root
    }

    /** Whether the device owner really joined the forced channel (needs the bot bind step). */
    fun channelStatus(): Result<JoinStatus> = runCatching {
        val (ok, body) = get("/api/v1/channel/status")
        if (!ok) throw RuntimeException(body)
        val root = gson.fromJson(body, Map::class.java)
        if (root["ok"] != true) throw RuntimeException("membership check failed")
        val d = root["data"] as? Map<*, *> ?: throw RuntimeException("bad response")
        JoinStatus(
            verify = d["verify"] as? Boolean ?: throw RuntimeException("missing verification policy"),
            bound = d["bound"] as? Boolean ?: false,
            joined = d["joined"] as? Boolean ?: false,
            reason = d["reason"]?.toString() ?: "",
            channel = d["channel"]?.toString() ?: "",
            botUsername = d["bot_username"]?.toString() ?: ""
        )
    }

    fun fetchNotice(): Result<Notice?> = runCatching {
        val (ok, body) = get("/api/v1/notice")
        if (!ok) return@runCatching null
        val root = gson.fromJson(body, Map::class.java)
        val d = root["data"] as? Map<*, *> ?: return@runCatching null
        val id = (d["id"] as? Number)?.toInt() ?: 0
        val text = d["text"]?.toString() ?: ""
        // The server-side "seen" flag is only delivery telemetry. Gating on it used to swallow a
        // broadcast forever whenever the ack landed without the notification actually displaying.
        if (id <= 0 || text.isBlank()) return@runCatching null
        Notice(id, text, d["url"]?.toString() ?: "")
    }

    fun ackNotice() {
        runCatching { post("/api/v1/notice/ack", mapOf("device_id" to Prefs.deviceId)) }
    }

    fun fetchServers(): Result<List<ServerItem>> = runCatching {
        val (ok, body) = get("/api/v1/servers")
        if (!ok) throw RuntimeException(body)
        val root = gson.fromJson(body, Map::class.java)
        val data = root["data"] as? Map<*, *> ?: throw RuntimeException("bad response")
        val list = data["servers"] as? List<*> ?: emptyList<Any>()
        list.mapNotNull { item ->
            val m = item as? Map<*, *> ?: return@mapNotNull null
            ServerItem(
                id = (m["id"] as? Number)?.toInt() ?: return@mapNotNull null,
                name = m["name"]?.toString() ?: "Server",
                protocol = m["protocol"]?.toString() ?: "",
                config = m["config"]?.toString() ?: "",
                country = m["country"]?.toString(),
                flag = m["flag"]?.toString(),
                sort_order = (m["sort_order"] as? Number)?.toInt()
            )
        }
    }

    /** The bot puts the fairness figures next to the user row; older bots omit them and that is fine. */
    private fun caps(data: Map<*, *>, user: Map<*, *>): Pair<Int, Int> {
        val cap = ((data["speed_cap_kbps"] ?: user["speed_cap_kbps"]) as? Number)?.toInt() ?: 0
        val peers = ((data["online_peers"] ?: user["online_peers"]) as? Number)?.toInt() ?: 0
        return cap to peers
    }

    fun fetchProfile(): Result<UserProfile> = runCatching {
        val (ok, body) = get("/api/v1/profile")
        if (!ok) throw RuntimeException(body)
        val root = gson.fromJson(body, Map::class.java)
        val data = root["data"] as? Map<*, *> ?: throw RuntimeException("bad response")
        val u = data["user"] as? Map<*, *> ?: throw RuntimeException("bad response")
        val (cap, peers) = caps(data, u)
        UserProfile(
            device_id = u["device_id"]?.toString() ?: Prefs.deviceId,
            lang = u["lang"]?.toString(),
            quota_bytes = (u["quota_bytes"] as? Number)?.toLong() ?: 0L,
            used_bytes = (u["used_bytes"] as? Number)?.toLong() ?: 0L,
            remaining_bytes = (u["remaining_bytes"] as? Number)?.toLong() ?: 0L,
            is_blocked = (u["is_blocked"] as? Number)?.toInt() ?: 0,
            speed_cap_kbps = cap,
            online_peers = peers
        )
    }

    /** Keeps the account visible in the bot's "online now" count while the tunnel is up. */
    fun heartbeat() {
        runCatching { post("/api/v1/heartbeat", mapOf("device_id" to Prefs.deviceId)) }
    }

    fun reportUsage(up: Long, down: Long): Result<UserProfile> = runCatching {
        val (ok, body) = post("/api/v1/usage", mapOf("device_id" to Prefs.deviceId, "bytes_up" to up, "bytes_down" to down))
        if (!ok) throw RuntimeException(body)
        // return minimal profile-like info
        val root = gson.fromJson(body, Map::class.java)
        val data = root["data"] as? Map<*, *> ?: emptyMap<String, Any>()
        val (cap, peers) = caps(data, data)
        UserProfile(
            device_id = Prefs.deviceId,
            lang = Prefs.lang,
            quota_bytes = (data["quota_bytes"] as? Number)?.toLong() ?: 0L,
            used_bytes = (data["used_bytes"] as? Number)?.toLong() ?: 0L,
            remaining_bytes = (data["remaining_bytes"] as? Number)?.toLong() ?: 0L,
            is_blocked = (data["is_blocked"] as? Number)?.toInt() ?: 0,
            speed_cap_kbps = cap,
            online_peers = peers
        )
    }

    fun fetchAd(placement: String): Result<AdItem?> = runCatching {
        val (ok, body) = get("/api/v1/ad?placement=$placement")
        if (!ok) return@runCatching null
        val root = gson.fromJson(body, Map::class.java)
        val data = root["data"] as? Map<*, *> ?: return@runCatching null
        val a = data["ad"] as? Map<*, *> ?: return@runCatching null
        AdItem(
            id = (a["id"] as? Number)?.toInt() ?: return@runCatching null,
            type = a["type"]?.toString() ?: "manual",
            placement = a["placement"]?.toString() ?: placement,
            title = a["title"]?.toString(),
            body = a["body"]?.toString(),
            image_url = a["image_url"]?.toString(),
            click_url = a["click_url"]?.toString(),
            admob_app_id = a["admob_app_id"]?.toString(),
            admob_unit_id = a["admob_unit_id"]?.toString()
        )
    }

    fun reportAdClick(adId: Int, placement: String) {
        runCatching {
            post("/api/v1/ad/click", mapOf("ad_id" to adId, "placement" to placement, "device_id" to Prefs.deviceId))
        }
    }

    /**
     * Proves the notification-placement ad reached this phone. The bot counts distinct device ids
     * from these calls, so an ad that was never displayed is never reported as sent.
     */
    fun reportAdSeen(adId: Int, placement: String) {
        runCatching {
            post("/api/v1/ad/seen", mapOf("ad_id" to adId, "placement" to placement, "device_id" to Prefs.deviceId))
        }
    }

    /**
     * The device's private inbound, if a wheel prize or an ad reward bought one. The panel keeps the
     * credentials, so this is the only place a config ever leaves the server, and it carries the link
     * the tunnel needs and nothing the user could forward to a friend.
     */
    fun fetchEndpoint(): Result<Endpoint?> = runCatching {
        val (ok, body) = get("/api/v1/endpoint")
        if (!ok) return@runCatching null
        val root = gson.fromJson(body, Map::class.java)
        val d = root["data"] as? Map<*, *> ?: return@runCatching null
        if (d["has"] != true) {
            Prefs.privateLink = ""
            Prefs.privateLabel = ""
            Prefs.privateSource = ""
            return@runCatching null
        }
        val link = d["link"]?.toString().orEmpty()
        if (link.isBlank()) return@runCatching null
        val ep = Endpoint(
            link = link,
            label = d["label"]?.toString() ?: "",
            protocol = d["protocol"]?.toString() ?: "",
            source = d["source"]?.toString() ?: "",
            remainingBytes = (d["remaining_bytes"] as? Number)?.toLong() ?: 0L,
            expiresAt = d["expires_at"]?.toString()
        )
        // Stored, never displayed: this is the only copy the app keeps and the tunnel is its sole reader.
        Prefs.privateLink = ep.link
        Prefs.privateLabel = ep.label
        Prefs.privateSource = ep.source
        ep
    }

    /** Claims the volume for a full-screen ad the user watched to the end. The server decides. */
    fun claimAdReward(adId: Int, placement: String, watchedMs: Long): Result<AdReward> = runCatching {
        val (ok, body) = post(
            "/api/v1/ad/reward",
            mapOf("ad_id" to adId, "placement" to placement, "watched_ms" to watchedMs, "device_id" to Prefs.deviceId)
        )
        val root = gson.fromJson(body, Map::class.java)
        val d = (root["data"] as? Map<*, *>) ?: emptyMap<Any, Any>()
        val error = (root["error"] ?: d["error"])?.toString() ?: ""
        if (!ok || (root["ok"] != true && error.isNotEmpty())) {
            return@runCatching AdReward(0.0, 0L, 0L, "", error)
        }
        AdReward(
            grantedGb = (d["granted_gb"] as? Number)?.toDouble() ?: 0.0,
            quotaAfter = (d["quota_after"] as? Number)?.toLong() ?: 0L,
            remainingBytes = (d["remaining_bytes"] as? Number)?.toLong() ?: 0L,
            endpoint = d["endpoint"]?.toString() ?: "",
            error = error
        )
    }
}



