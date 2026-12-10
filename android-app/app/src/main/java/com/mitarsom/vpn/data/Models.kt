package com.mitarsom.vpn.data

data class ServerItem(
    val id: Int,
    val name: String,
    val protocol: String,
    val config: String,
    val country: String?,
    val flag: String?,
    val sort_order: Int?
)

data class UserProfile(
    val device_id: String,
    val lang: String?,
    val quota_bytes: Long,
    val used_bytes: Long,
    val remaining_bytes: Long,
    val is_blocked: Int,
    /** Per-user down/up cap in KB/s the bot derives from how many users are online at once. */
    val speed_cap_kbps: Int = 0,
    val online_peers: Int = 0
)

data class AdItem(
    val id: Int,
    val type: String,
    val placement: String,
    val title: String?,
    val body: String?,
    val image_url: String?,
    val click_url: String?,
    val admob_app_id: String?,
    val admob_unit_id: String?
)

data class JoinStatus(
    val verify: Boolean,
    val bound: Boolean,
    val joined: Boolean,
    val reason: String = "",
    val channel: String = "",
    val botUsername: String = ""
) {
    val canProceed: Boolean
        get() = (!verify && reason == "disabled") ||
            (verify && bound && joined && channel.isNotBlank() &&
                reason in setOf("member", "administrator", "creator"))
}

data class Notice(
    val id: Int,
    val text: String,
    val url: String
)

/** One bot-defined navigation button: label plus a target (telegram handle, url, or app:* action). */
data class NavItem(val label: String, val target: String)

/**
 * The device's own inbound, created on the 3x-ui panel by a wheel prize or an ad reward. The app gets
 * the link and nothing else: no panel address, no credentials, and no way to read the link back out.
 */
data class Endpoint(
    val link: String,
    val label: String,
    val protocol: String,
    val source: String,
    val remainingBytes: Long,
    val expiresAt: String?
)

/** Answer to "I watched the whole full-screen ad", with the volume the bot agreed to pay. */
data class AdReward(
    val grantedGb: Double,
    val quotaAfter: Long,
    val remainingBytes: Long,
    val endpoint: String,
    val error: String
)

