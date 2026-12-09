package com.mitarsom.vpn.data

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("nova_prefs", Context.MODE_PRIVATE)
        if (deviceId.isEmpty()) {
            deviceId = UUID.randomUUID().toString()
        }
    }

    var deviceId: String
        get() = sp.getString("device_id", "") ?: ""
        set(v) = sp.edit().putString("device_id", v).apply()

    var lang: String
        get() = sp.getString("lang", "fa") ?: "fa"
        set(v) = sp.edit().putString("lang", v).apply()

    var selectedServerId: Int
        get() = sp.getInt("selected_server_id", -1)
        set(v) = sp.edit().putInt("selected_server_id", v).apply()

    var selectedServerName: String
        get() = sp.getString("selected_server_name", "") ?: ""
        set(v) = sp.edit().putString("selected_server_name", v).apply()

    var selectedServerConfig: String
        get() = sp.getString("selected_server_config", "") ?: ""
        set(v) = sp.edit().putString("selected_server_config", v).apply()

    var selectedServerProtocol: String
        get() = sp.getString("selected_server_protocol", "") ?: ""
        set(v) = sp.edit().putString("selected_server_protocol", v).apply()

    var lastTotalBytes: Long
        get() = sp.getLong("last_total_bytes", 0L)
        set(v) = sp.edit().putLong("last_total_bytes", v).apply()

    var apiBaseUrl: String
        get() = sp.getString("api_base_url", "") ?: ""
        set(v) = sp.edit().putString("api_base_url", v).apply()

    var channelUrl: String
        get() = sp.getString("channel_url", "") ?: ""
        set(v) = sp.edit().putString("channel_url", v).apply()

    var theme: String
        get() = sp.getString("theme", "") ?: ""
        set(v) = sp.edit().putString("theme", v).apply()

    var navTop: String
        get() = sp.getString("nav_top", "") ?: ""
        set(v) = sp.edit().putString("nav_top", v).apply()

    var navBottom: String
        get() = sp.getString("nav_bottom", "") ?: ""
        set(v) = sp.edit().putString("nav_bottom", v).apply()

    var verifyJoin: Boolean
        get() = sp.getBoolean("verify_join", true)
        set(v) = sp.edit().putBoolean("verify_join", v).apply()

    var botUsername: String
        get() = sp.getString("bot_username", "") ?: ""
        set(v) = sp.edit().putString("bot_username", v).apply()

    var support: String
        get() = sp.getString("support", "") ?: ""
        set(v) = sp.edit().putString("support", v).apply()

    /** Highest broadcast id the device already showed as a notification. */
    var seenBroadcastId: Int
        get() = sp.getInt("broadcast_id", 0)
        set(v) = sp.edit().putInt("broadcast_id", v).apply()
}
