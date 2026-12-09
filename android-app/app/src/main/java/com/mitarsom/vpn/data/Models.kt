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
    val is_blocked: Int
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

