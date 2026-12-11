package com.mitarsom.vpn.ui

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.annotations.SerializedName
import com.mitarsom.vpn.BuildConfig
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 1.3.8 UI - server-driven labels and stickers.
 *
 * Self-contained on purpose: its own [SharedPreferences] (`n138_ui`), its own OkHttp client, no
 * imports of Prefs/ApiClient. The admin can rename any label and swap any Lottie sticker without
 * shipping an APK. Everything network-shaped is wrapped in runCatching and executed off the main
 * thread, so a dead API changes nothing the user sees except the stale-but-valid cache.
 */
object UiText {

    /** The canonical overridable keys with their Persian description, for the bot's list command. */
    val KEYS: List<Pair<String, String>> = listOf(
        "app_name" to "نام برنامه",
        "tagline" to "شعار زیر نام",
        "subtitle" to "زیرنویس اصلی",
        "status_off" to "وضعیت: قطع",
        "status_on" to "وضعیت: وصل",
        "status_connecting" to "وضعیت: در حال اتصال",
        "status_hint_off" to "راهنمای حالت قطع",
        "status_hint_on" to "راهنمای حالت وصل",
        "btn_connect" to "دکمه وصل شدن",
        "btn_disconnect" to "دکمه قطع",
        "quota_title" to "عنوان کارت حجم",
        "quota_fair" to "عنوان مصرف منصفانه",
        "server_label" to "برچسب سرور",
        "server_private" to "سرور اختصاصی",
        "speed_down" to "سرعت دانلود",
        "speed_up" to "سرعت آپلود",
        "speed_ping" to "پینگ",
        "bar_test" to "دکمه تست سرعت",
        "bar_volume" to "دکمه گردونه حجم",
        "bar_channel" to "دکمه کانال تلگرام",
        "bar_ad" to "دکمه تماشای تبلیغ",
        "ad_button" to "دکمه تماضای آگهی",
        "ad_reward_hint" to "راهنمای جایزه آگهی",
        "wheel_title" to "عنوان گردونه",
        "wheel_spin" to "دکمه چرخش گردونه",
        "wheel_wait" to "پیام انتظار گردونه",
        "test_title" to "عنوان تست سرعت",
        "test_start" to "دکمه شروع تست",
        "test_down" to "برچسب دانلود تست",
        "test_up" to "برچسب آپلود تست",
        "test_ping" to "برچسب پینگ تست",
        "test_again" to "دکمه تکرار تست",
        "menu_settings" to "منو: تنظیمات",
        "menu_servers" to "منو: سرورها",
        "menu_themes" to "منو: پوسته‌ها",
        "menu_about" to "منو: درباره",
        "menu_exit" to "منو: خروج",
        "add_volume" to "دکمه افزودن حجم"
    )

    // ------------------------------------------------------------- storage --

    private const val SP_NAME = "n138_ui"
    private const val STICKER_DIR = "n138_stickers"
    private const val REFRESH_MS = 5L * 60L * 1000L

    private val gson = Gson()
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var appCtx: Context? = null
    @Volatile private var stringsCache: Map<String, String>? = null
    @Volatile private var stickerCache: Map<String, StickerSpec>? = null
    @Volatile private var lastRefreshAt = 0L
    private val refreshLock = Any()

    private class StickerSpec(
        @SerializedName("name") val name: String?,
        @SerializedName("json_url") val url: String?,
        @SerializedName("updated_at") val updatedAt: String?
    )

    private fun sp(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    /**
     * Pulls `/api/v1/ui` at most once every five minutes; safe from any thread. The first call
     * after process start always fires (unless one is already in flight).
     *
     * [onReady] runs on the main thread once this fetch has settled, so a screen can repaint its
     * labels and emoji with whatever just arrived instead of waiting for the next resume.
     */
    fun refresh(context: Context, onReady: (() -> Unit)? = null) {
        val app = context.applicationContext
        appCtx = app
        val now = System.currentTimeMillis()
        val due: Boolean = synchronized(refreshLock) {
            if (now - lastRefreshAt < REFRESH_MS) false
            else {
                lastRefreshAt = now
                true
            }
        }
        if (!due) return
        bg138 {
            runCatching { doRefresh(app) }
            if (onReady != null) mainHandler.post { runCatching { onReady() } }
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun doRefresh(app: Context) {
        val data = getEnvelope(app, "/api/v1/ui", "") ?: return
        handleUiPayload(app, data)
    }

    /** Kept tiny on purpose: parse, cache in memory, persist, then refresh changed stickers. */
    private fun handleUiPayload(app: Context, data: JsonObject) {
        val ed = app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).edit()
        val sMap = HashMap<String, String>()
        (data.get("strings") as? JsonObject)?.entrySet()?.forEach { e ->
            val v = e.value
            if (v != null && v.isJsonPrimitive) sMap[e.key] = v.asString
        }
        val stMap = HashMap<String, StickerSpec>()
        (data.get("stickers") as? JsonObject)?.entrySet()?.forEach { e ->
            val o = e.value as? JsonObject ?: return@forEach
            val name = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val url = o.get("json_url")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            val at = o.get("updated_at")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
            if (url.isNotEmpty()) stMap[e.key] = StickerSpec(name, url, at)
        }
        val ts = data.get("ts")?.takeIf { it.isJsonPrimitive }?.asString ?: ""
        ed.putString("strings", gson.toJson(sMap))
        ed.putString("stickers", gson.toJson(stMap))
        ed.putString("ts", ts)
        ed.apply()
        stringsCache = sMap
        stickerCache = stMap
        // re-download only the stickers whose updated_at moved
        for ((slot, spec) in stMap) {
            val seen = app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                .getString("st_at_$slot", "") ?: ""
            if (seen != spec.updatedAt) {
                if (downloadSticker(app, slot, spec)) {
                    app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).edit()
                        .putString("st_at_$slot", spec.updatedAt ?: "").apply()
                }
            }
        }
    }

    private fun downloadSticker(app: Context, slot: String, spec: StickerSpec): Boolean {
        val safeSlot = slot.replace(Regex("[^A-Za-z0-9_]"), "_")
        if (safeSlot.isEmpty()) return false
        val raw = spec.url ?: return false
        val full = if (raw.startsWith("http")) raw else base() + (if (raw.startsWith("/")) raw else "/$raw")
        return runCatching {
            val req = Request.Builder().url(full).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val body = resp.body?.string() ?: return@use false
                val trimmed = body.trimStart()
                if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return@use false
                val dir = File(app.cacheDir, STICKER_DIR)
                if (!dir.isDirectory) dir.mkdirs()
                File(dir, "$safeSlot.json").writeText(body)
                true
            }
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- read --

    /** Overridden text for [key], or [fallback]. Never blocks; reads the warm cache only. */
    fun str(key: String, fallback: String): String {
        val map = stringsCache ?: loadStrings()
        return map[key]?.takeIf { it.isNotEmpty() } ?: fallback
    }

    /** [str] with a resource id as the fallback source. */
    fun strRes(key: String, context: Context, resId: Int): String =
        str(key, context.getString(resId))

    /**
     * Lottie source for a sticker [slot]: the absolute path of the cached override file when one
     * exists and parses as JSON, otherwise the built-in asset name [fallbackAsset]. Lottie's
     * `setAnimation(String)` accepts an absolute file path directly, so the caller can pass the
     * result through unchanged.
     */
    fun lottieAsset(context: Context, slot: String, fallbackAsset: String): String {
        val f = stickerFile(context, slot) ?: return fallbackAsset
        return if (f.isFile && f.length() > 2L) f.absolutePath else fallbackAsset
    }

    /** True when the server has taken over this [slot] (cached sticker file on disk). */
    fun isOverride(context: Context, slot: String): Boolean {
        val f = stickerFile(context, slot) ?: return false
        return f.isFile && f.length() > 2L
    }

    private fun stickerFile(context: Context, slot: String): File? {
        val safe = slot.replace(Regex("[^A-Za-z0-9_]"), "_")
        if (safe.isEmpty()) return null
        return File(File(context.applicationContext.cacheDir, STICKER_DIR), "$safe.json")
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadStrings(): Map<String, String> {
        val ctx = appCtx ?: return emptyMap()
        return runCatching {
            val raw = sp(ctx).getString("strings", "") ?: ""
            if (raw.isEmpty()) {
                emptyMap()
            } else {
                gson.fromJson(raw, HashMap::class.java) as? HashMap<String, String> ?: emptyMap()
            }
        }.getOrDefault(emptyMap())
    }

    // ------------------------------------------------------- wheel network --

    /**
     * Blocking GET of `/api/v1/wheel`; call it from a background thread only (see [WheelSheet]).
     * Returns null on any failure - the wheel then simply shows the offline line.
     */
    fun wheelState(context: Context, deviceId: String = ""): WheelState? {
        val data = getEnvelope(context, "/api/v1/wheel", deviceId.ifEmpty { deviceIdOf(context) }) ?: return null
        return runCatching { gson.fromJson(data, WheelState::class.java) }.getOrNull()
    }

    /** Blocking POST of `/api/v1/wheel/spin`; never throws, see [SpinResult]. */
    fun spin(context: Context, deviceId: String = ""): SpinResult {
        val id = deviceId.ifEmpty { deviceIdOf(context) }
        return runCatching {
            val req = Request.Builder()
                .url(base() + "/api/v1/wheel/spin")
                .header("Accept", "application/json")
                .header("X-Device-Id", id)
                .post("{}".toRequestBody(JSON_TYPE))
                .build()
            http.newCall(req).execute().use { resp ->
                val root = runCatching { gson.fromJson(resp.body?.string(), JsonObject::class.java) }
                    .getOrNull() ?: return@use SpinResult(false, "net", 0, null)
                val ok = root.get("ok")?.let { it.isJsonPrimitive && it.asBoolean } == true
                val data = root.getAsJsonObject("data")
                if (ok && data != null) {
                    val p = runCatching { gson.fromJson(data, Prize::class.java) }.getOrNull()
                    if (p != null) SpinResult(true, null, 0, p)
                    else SpinResult(false, "net", 0, null)
                } else {
                    val err = root.get("error")?.takeIf { it.isJsonPrimitive }?.asString ?: "off"
                    val next = root.get("next_in_s")?.takeIf { it.isJsonPrimitive }
                        ?.asInt ?: 0
                    SpinResult(false, if (resp.code == 429) "cooldown" else err, next, null)
                }
            }
        }.getOrDefault(SpinResult(false, "net", 0, null))
    }

    /** One guarded GET that unwraps the `{"ok":true,"data":{...}}` envelope. */
    private fun getEnvelope(context: Context, path: String, deviceId: String): JsonObject? {
        return runCatching {
            val req = Request.Builder()
                .url(base() + path)
                .header("Accept", "application/json")
                .apply { if (deviceId.isNotEmpty()) header("X-Device-Id", deviceId) }
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = gson.fromJson(resp.body?.string(), JsonObject::class.java) ?: return@use null
                val ok = root.get("ok")?.let { it.isJsonPrimitive && it.asBoolean } == true
                if (!ok) {
                    // The wheel answers {"ok":false,"error":"off"} when disabled - map that to an
                    // explicitly disabled state instead of a fake network failure.
                    val err = root.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                    return@use if (err == "off") JsonObject().apply { addProperty("enabled", false) } else null
                }
                root.getAsJsonObject("data")
            }
        }.getOrNull()
    }

    private fun base(): String = BuildConfig.API_BASE_URL.trimEnd('/')

    /**
     * Reads the device id straight from the shared preference file instead of importing Prefs,
     * so this object stays dependency-free (the file is a plain XML store).
     */
    private fun deviceIdOf(context: Context): String = runCatching {
        context.applicationContext
            .getSharedPreferences("nova_prefs", Context.MODE_PRIVATE)
            .getString("device_id", "") ?: ""
    }.getOrDefault("")

    /**
     * Sticker the admin painted for palette [theme], or [fallbackAsset]. Keys are `theme_<name>` - the
     * same names the bot writes, and safe after [stickerFile]'s sanitizer.
     */
    fun themeAsset(context: Context, theme: String?, fallbackAsset: String): String {
        val name = theme?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '_' } }
            ?: return fallbackAsset
        return lottieAsset(context, "theme_$name", fallbackAsset)
    }

    /**
     * Header artwork: the active palette's own sticker, then the shared `header` slot, then the built-in
     * emoji, so a sticker bought for one theme never shows up inside another.
     */
    fun headerAsset(context: Context, builtIn: String): String {
        val own = themeAsset(context, themeOf(context), "")
        return if (own.isNotEmpty()) own else lottieAsset(context, "header", builtIn)
    }

    /** Theme the device is showing; read straight from the pref file, like [deviceIdOf]. */
    private fun themeOf(context: Context): String = runCatching {
        context.applicationContext
            .getSharedPreferences("nova_prefs", Context.MODE_PRIVATE)
            .getString("theme", "") ?: ""
    }.getOrDefault("")

    private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
}

// ---------------------------------------------------------- wheel contracts --

/** One slice as described by `GET /api/v1/wheel`. */
data class WheelSegment(
    @SerializedName("i") var i: Int = 0,
    @SerializedName("label") var label: String? = "",
    @SerializedName("emoji") var emoji: String? = "",
    @SerializedName("kind") var kind: String? = "",
    @SerializedName("amount") var amount: Double = 0.0,
    @SerializedName("weight") var weight: Int = 0
)

/** The prize the user last won, echoed by the server for display only. */
data class WheelLast(
    @SerializedName("slot") var slot: Int = 0,
    @SerializedName("label") var label: String? = "",
    @SerializedName("emoji") var emoji: String? = "",
    @SerializedName("at") var at: String? = ""
)

/** Full wheel description; fields are vars so [WheelSheet] can heal a stale local view. */
data class WheelState(
    @SerializedName("enabled") var enabled: Boolean = false,
    @SerializedName("available") var available: Boolean = false,
    @SerializedName("next_in_s") var nextInS: Int = 0,
    @SerializedName("cooldown_h") var cooldownH: Int = 48,
    @SerializedName("segments") var segments: List<WheelSegment>? = null,
    @SerializedName("last") var last: WheelLast? = null
)

/** A won segment, identical shape for `last` history and the spin response. */
data class Prize(
    @SerializedName("slot") val slot: Int = 0,
    @SerializedName("label") val label: String? = "",
    @SerializedName("emoji") val emoji: String? = "",
    @SerializedName("kind") val kind: String? = "",
    @SerializedName("amount") val amount: Double = 0.0,
    @SerializedName("quota_after") val quotaAfter: Long = 0L,
    @SerializedName("endpoint") val endpoint: String? = "",
    @SerializedName("panel_error") val panelError: String? = "",
    @SerializedName("remaining_bytes") val remainingBytes: Long = 0L
)

/** Outcome of the spin POST: exactly one of prize / error is meaningful. */
data class SpinResult(
    val ok: Boolean,
    val error: String?,
    val nextInS: Int,
    val prize: Prize?
)
