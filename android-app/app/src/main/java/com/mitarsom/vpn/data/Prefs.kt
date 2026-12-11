package com.mitarsom.vpn.data

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("nova_prefs", Context.MODE_PRIVATE)
        // Remember the pre-1.3.4 random id so the bot can move that account's quota onto the
        // stable one instead of handing out a fresh allowance.
        if (legacyDeviceId.isEmpty()) legacyDeviceId = deviceId
        val stable = stableDeviceId(ctx)
        if (stable.isNotEmpty()) deviceId = stable
        if (deviceId.isEmpty()) deviceId = UUID.randomUUID().toString()
    }

    /**
     * ANDROID_ID is derived from the device, the user and the app signing key, and it survives an
     * uninstall. Keying the quota on it is what stops "delete the app, reinstall, get 1 GB again".
     */
    private fun stableDeviceId(ctx: Context): String = try {
        val raw = android.provider.Settings.Secure.getString(
            ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID
        )
        if (raw.isNullOrBlank()) "" else {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            "ay" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest).take(22)
        }
    } catch (_: Throwable) {
        ""
    }

    var deviceId: String
        get() = sp.getString("device_id", "") ?: ""
        set(v) = sp.edit().putString("device_id", v).apply()

    /** The random UUID this install used before the identity became hardware-derived. */
    var legacyDeviceId: String
        get() = sp.getString("legacy_device_id", "") ?: ""
        set(v) = sp.edit().putString("legacy_device_id", v).apply()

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

    /** Newest uncaught exception on this device, readable from the about screen. */
    var lastCrash: String
        get() = sp.getString("last_crash", "") ?: ""
        set(v) = sp.edit().putString("last_crash", v).apply()

    var channelUrl: String
        get() = sp.getString("channel_url", "") ?: ""
        set(v) = sp.edit().putString("channel_url", v).apply()

    var theme: String
        get() = sp.getString("theme", "") ?: ""
        set(v) = sp.edit().putString("theme", v).apply()

    /**
     * Set once the user picks a palette from the emoji menu. Without it every register would hand
     * the choice back to the bot's app_theme setting and the pick would vanish on the next launch.
     */
    var themeLocked: Boolean
        get() = sp.getBoolean("theme_locked", false)
        set(v) = sp.edit().putBoolean("theme_locked", v).apply()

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

    /** Highest broadcast id the device already showed as a notification. */
    var seenBroadcastId: Int
        get() = sp.getInt("broadcast_id", 0)
        set(v) = sp.edit().putInt("broadcast_id", v).apply()

    /** Per-user down/up ceiling in KB/s from the bot's fairness maths. 0 disables the shaper. */
    var speedCapKbps: Int
        get() = sp.getInt("speed_cap_kbps", 0)
        set(v) = sp.edit().putInt("speed_cap_kbps", v).apply()

    /** Headline the admin writes in the bot for broadcast/ad notifications. Empty = built-in text. */
    var noticeTitle: String
        get() = sp.getString("notice_title", "") ?: ""
        set(v) = sp.edit().putString("notice_title", v).apply()

    /** Headline for the ongoing "VPN connected" notification, also admin-written. */
    var notifTitle: String
        get() = sp.getString("notif_title", "") ?: ""
        set(v) = sp.edit().putString("notif_title", v).apply()

    /** Master ad switch from the bot. Off means no banner and no ad notifications at all. */
    var adEnabled: Boolean
        get() = sp.getBoolean("ad_enabled", true)
        set(v) = sp.edit().putBoolean("ad_enabled", v).apply()

    var notifAdEnabled: Boolean
        get() = sp.getBoolean("notif_ad_enabled", true)
        set(v) = sp.edit().putBoolean("notif_ad_enabled", v).apply()

    /** Separate switch for the banner on the home screen only. */
    var topBannerEnabled: Boolean
        get() = sp.getBoolean("top_banner_enabled", true)
        set(v) = sp.edit().putBoolean("top_banner_enabled", v).apply()

    /** The bottom-bar «تماشای تبلیغ» button; off hides the button, not just the reward. */
    var connectAdEnabled: Boolean
        get() = sp.getBoolean("connect_ad_enabled", true)
        set(v) = sp.edit().putBoolean("connect_ad_enabled", v).apply()

    /** Highest notification-ad id this phone has actually shown as a notification. */
    var seenAdNotifId: Int
        get() = sp.getInt("ad_notif_id", 0)
        set(v) = sp.edit().putInt("ad_notif_id", v).apply()

    /** Second identity sent with register so a reinstall cannot farm the free allowance. */
    var fingerprint: String
        get() = sp.getString("fp", "") ?: ""
        set(v) = sp.edit().putString("fp", v).apply()

    /** What the bot answered to the first-run grant, kept so the greeting is shown exactly once. */
    var claimReason: String
        get() = sp.getString("claim_reason", "") ?: ""
        set(v) = sp.edit().putString("claim_reason", v).apply()

    var claimGb: Double
        get() = sp.getFloat("claim_gb", 0f).toDouble()
        set(v) = sp.edit().putFloat("claim_gb", v.toFloat()).apply()

    /** The device's own panel inbound. Empty means this user is still on the shared list. */
    var privateLink: String
        get() = sp.getString("private_link", "") ?: ""
        set(v) = sp.edit().putString("private_link", v).apply()

    var privateLabel: String
        get() = sp.getString("private_label", "") ?: ""
        set(v) = sp.edit().putString("private_label", v).apply()

    var privateSource: String
        get() = sp.getString("private_source", "") ?: ""
        set(v) = sp.edit().putString("private_source", v).apply()

    /** yyyy-mm-dd of the last granted ad reward plus how many were paid that day. */
    var adRewardDay: String
        get() = sp.getString("ad_reward_day", "") ?: ""
        set(v) = sp.edit().putString("ad_reward_day", v).apply()

    var adRewardCount: Int
        get() = sp.getInt("ad_reward_count", 0)
        set(v) = sp.edit().putInt("ad_reward_count", v).apply()
}
