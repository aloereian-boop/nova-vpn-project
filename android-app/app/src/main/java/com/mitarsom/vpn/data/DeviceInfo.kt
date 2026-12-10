package com.mitarsom.vpn.data

import android.app.ActivityManager
import android.content.Context
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import android.telephony.TelephonyManager
import android.util.DisplayMetrics
import androidx.core.content.ContextCompat
import com.mitarsom.vpn.BuildConfig
import java.util.Locale
import java.util.TimeZone

/** Everything the app may report about the handset; sent once with the register call. */
object DeviceInfo {
    fun collect(ctx: Context): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        put(out, "model", Build.MODEL)
        put(out, "brand", Build.BRAND)
        put(out, "manufacturer", Build.MANUFACTURER)
        put(out, "device", Build.DEVICE)
        put(out, "product", Build.PRODUCT)
        put(out, "board", Build.BOARD)
        put(out, "hardware", Build.HARDWARE)
        put(out, "android", Build.VERSION.RELEASE)
        put(out, "sdk_int", Build.VERSION.SDK_INT)
        put(out, "incremental", Build.VERSION.INCREMENTAL)
        put(out, "app_version", BuildConfig.VERSION_NAME)
        put(out, "app_version_code", BuildConfig.VERSION_CODE)
        put(out, "locale", Locale.getDefault().toString())
        put(out, "timezone", runCatching { TimeZone.getDefault().id }.getOrNull())
        put(out, "installer", installer(ctx))
        put(out, "screen", screen(ctx))
        put(out, "ram_mb", ramMb(ctx))
        put(out, "storage_gb", storageGb(ctx))
        put(out, "battery", battery(ctx))
        put(out, "network", network(ctx))
        put(out, "operator", operator(ctx))
        put(out, "uptime_s", uptimeSeconds())
        return out
    }

    private fun put(map: MutableMap<String, Any?>, key: String, value: Any?) {
        if (value != null) map[key] = value
    }

    private fun installer(ctx: Context): String? = runCatching {
        val pm = ctx.packageManager
        if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(ctx.packageName).installingPackageName
        else pm.getInstallerPackageName(ctx.packageName)
    }.getOrNull()

    private fun screen(ctx: Context): String? = runCatching {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getMetrics(dm)
        "${dm.widthPixels}x${dm.heightPixels} @${dm.densityDpi}dpi"
    }.getOrNull()

    private fun ramMb(ctx: Context): Long? = runCatching {
        val info = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        info.totalMem / 1048576L
    }.getOrNull()

    private fun storageGb(ctx: Context): Double? = runCatching {
        val stat = StatFs(ctx.filesDir.absolutePath)
        "%.1f".format(stat.blockCountLong * stat.blockSizeLong / 1073741824.0).toDouble()
    }.getOrNull()

    /** ACTION_BATTERY_CHANGED is a sticky broadcast: a null receiver still returns the intent. */
    private fun battery(ctx: Context): String? = runCatching {
        val intent = ctx.registerReceiver(null, IntentFilter(IntentFilter_BATTERY)) ?: return@runCatching null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return@runCatching null
        val charging = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
        "${level * 100 / scale}%" + if (charging) " ⚡" else ""
    }.getOrNull()

    private val IntentFilter_BATTERY = "android.intent.action.BATTERY_CHANGED"

    private fun network(ctx: Context): String? = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching "none"
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            else -> "other"
        }
    }.getOrNull()

    private fun operator(ctx: Context): String? = runCatching {
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return@runCatching null
        val name = runCatching {
            if (Build.VERSION.SDK_INT >= 28) tm.simCarrierIdName?.toString() else tm.networkOperatorName
        }.getOrNull()
        val cc = runCatching { tm.simCountryIso?.uppercase(Locale.US) }.getOrNull()
        listOfNotNull(name?.takeIf { it.isNotBlank() }, cc?.takeIf { it.length == 2 })
            .joinToString(" ").trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun uptimeSeconds(): Long =
        System.currentTimeMillis() / 1000L - android.os.SystemClock.elapsedRealtime() / 1000L

    /**
     * Second identity for the free-1-GB guard. ANDROID_ID alone is already stable across an
     * uninstall, but it flips after a factory reset or a different signing key, so the install
     * timestamp and the hardware strings ride along and the bot remembers the pair.
     */
    fun fingerprint(ctx: Context): String = runCatching {
        val androidId = runCatching {
            android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val installed = runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).firstLoadTime.toLong()
            } else 0L
        }.getOrDefault(0L)
        val raw = listOf(
            androidId, Build.BRAND, Build.MODEL, Build.DEVICE, Build.HARDWARE,
            Build.VERSION.INCREMENTAL, installed.toString()
        ).joinToString("|")
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())).take(43)
    }.getOrDefault("")
}
