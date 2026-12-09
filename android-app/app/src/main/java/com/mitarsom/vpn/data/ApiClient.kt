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
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private fun base(): String {
        val custom = Prefs.apiBaseUrl.trim().trimEnd('/')
        return if (custom.isNotBlank()) custom else BuildConfig.API_BASE_URL.trimEnd('/')
    }

    private fun get(path: String): Pair<Boolean, String> {
        val req = Request.Builder()
            .url("${base()}$path")
            .addHeader("X-Device-Id", Prefs.deviceId)
            .addHeader("X-API-Secret", BuildConfig.API_SECRET)
            .addHeader("bypass-tunnel-reminder", "true")
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            return resp.isSuccessful to body
        }
    }

    private fun post(path: String, map: Map<String, Any?>): Pair<Boolean, String> {
        val payload = gson.toJson(map)
        val req = Request.Builder()
            .url("${base()}$path")
            .post(payload.toRequestBody(jsonType))
            .addHeader("X-Device-Id", Prefs.deviceId)
            .addHeader("X-API-Secret", BuildConfig.API_SECRET)
            .addHeader("bypass-tunnel-reminder", "true")
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            return resp.isSuccessful to body
        }
    }

    fun register(ctx: android.content.Context): Result<Map<String, Any>> = runCatching {
        val info = runCatching { DeviceInfo.collect(ctx) }.getOrDefault(emptyMap())
        val (ok, body) = post(
            "/api/v1/register",
            mapOf("device_id" to Prefs.deviceId, "lang" to Prefs.lang, "device" to info)
        )
        if (!ok) throw RuntimeException("register failed: $body")
        val type = object : TypeToken<Map<String, Any>>() {}.type
        val root: Map<String, Any> = gson.fromJson(body, type)
        val settings = (root["data"] as? Map<*, *>)?.get("settings") as? Map<*, *>
        when (val channel = settings?.get("force_join_channel")?.toString()?.trim()) {
            null, "", "-" -> Unit
            else -> Prefs.channelUrl = if (channel.contains("/")) channel else "https://t.me/$channel"
        }
        settings?.get("app_theme")?.toString()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { Prefs.theme = it }
        settings?.get("nav_top")?.toString()?.let { Prefs.navTop = it }
        settings?.get("nav_bottom")?.toString()?.let { Prefs.navBottom = it }
        Prefs.verifyJoin = settings?.get("verify_join")?.toString()?.trim() != "0"
        settings?.get("bot_username")?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { Prefs.botUsername = it }
        settings?.get("support_username")?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "-" }?.let { Prefs.support = it }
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
        if (id <= 0 || text.isBlank() || d["seen"] as? Boolean == true) return@runCatching null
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

    fun fetchProfile(): Result<UserProfile> = runCatching {
        val (ok, body) = get("/api/v1/profile")
        if (!ok) throw RuntimeException(body)
        val root = gson.fromJson(body, Map::class.java)
        val data = root["data"] as? Map<*, *> ?: throw RuntimeException("bad response")
        val u = data["user"] as? Map<*, *> ?: throw RuntimeException("bad response")
        UserProfile(
            device_id = u["device_id"]?.toString() ?: Prefs.deviceId,
            lang = u["lang"]?.toString(),
            quota_bytes = (u["quota_bytes"] as? Number)?.toLong() ?: 0L,
            used_bytes = (u["used_bytes"] as? Number)?.toLong() ?: 0L,
            remaining_bytes = (u["remaining_bytes"] as? Number)?.toLong() ?: 0L,
            is_blocked = (u["is_blocked"] as? Number)?.toInt() ?: 0
        )
    }

    fun reportUsage(up: Long, down: Long): Result<UserProfile> = runCatching {
        val (ok, body) = post("/api/v1/usage", mapOf("device_id" to Prefs.deviceId, "bytes_up" to up, "bytes_down" to down))
        if (!ok) throw RuntimeException(body)
        // return minimal profile-like info
        val root = gson.fromJson(body, Map::class.java)
        val data = root["data"] as? Map<*, *> ?: emptyMap<String, Any>()
        UserProfile(
            device_id = Prefs.deviceId,
            lang = Prefs.lang,
            quota_bytes = (data["quota_bytes"] as? Number)?.toLong() ?: 0L,
            used_bytes = (data["used_bytes"] as? Number)?.toLong() ?: 0L,
            remaining_bytes = (data["remaining_bytes"] as? Number)?.toLong() ?: 0L,
            is_blocked = (data["is_blocked"] as? Number)?.toInt() ?: 0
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
}



