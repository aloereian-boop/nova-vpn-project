package com.mitarsom.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.ui.AdNotifier
import com.mitarsom.vpn.ui.MainActivity
import com.mitarsom.vpn.ui.Notices
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class NovaVpnService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null
    private var coreController: CoreController? = null
    private val running = AtomicBoolean(false)
    private var statsThread: Thread? = null
    private var lastNotifAt = 0L
    private var lastNotifText = ""
    private var sessionUp = 0L
    private var sessionDown = 0L
    private var pendingUp = 0L
    private var pendingDown = 0L
    private var relay: TrafficRelay? = null

    private fun stopRelay() {
        val current = relay ?: return
        relay = null
        runCatching { current.stop() }
    }

    override fun onCreate() {
        super.onCreate()
        initCoreEnvSafe()
    }

    private fun initCoreEnvSafe(): Boolean {
        if (coreEnvReady.get()) return true
        synchronized(this) {
            if (coreEnvReady.get()) return true
            try { Seq.setContext(applicationContext) } catch (_: Throwable) {}
            return try {
                // The asset path must stay identical for the whole process lifetime: Xray caches
                // geodata matchers keyed by the path it saw first, and a later core start rejects
                // them with "failed to reload environment settings".
                val assetsDir = File(filesDir, "xray-assets").apply { mkdirs() }
                val geoOk = ensureGeoAsset(assetsDir, "geoip.dat") and ensureGeoAsset(assetsDir, "geosite.dat")
                File(assetsDir, ".nomedia").runCatching { createNewFile() }
                Libv2ray.initCoreEnv(assetsDir.absolutePath, deviceIdString())
                coreEnvReady.set(true)
                geoAssetsOk = geoOk
                true
            } catch (t: Throwable) {
                lastInitError = "${t.javaClass.simpleName}: ${t.message}"
                false
            }
        }
    }

    private fun ensureGeoAsset(dir: File, name: String): Boolean {
        val out = File(dir, name)
        if (out.exists() && out.length() > MIN_GEO_SIZE) return true
        if (out.exists()) out.delete()
        return try {
            assets.open(name).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out.length() > MIN_GEO_SIZE
        } catch (_: Throwable) {
            if (out.exists()) out.delete()
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val configLink = intent.getStringExtra(EXTRA_CONFIG) ?: ""
                startForegroundNotification()
                Thread { startTunnel(configLink) }.start()
            }
            ACTION_DISCONNECT -> {
                stopTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun startTunnel(configLink: String) {
        stopTunnel(silent = true)
        sessionUp = 0L
        sessionDown = 0L
        pendingUp = 0L
        pendingDown = 0L
        try {
            if (!initCoreEnvSafe()) {
                sendStatus(false, "error:core env init failed: ${lastInitError ?: "unknown"} (geoAssets=${if (geoAssetsOk) "ok" else "missing"})")
                return
            }
            val fullConfig = V2rayConfigBuilder.build(configLink)

            val builder = Builder()
                .setSession("AyandeVPN")
                .setMtu(1500)
                .addAddress("10.10.0.2", 30)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .addDisallowedApplication(packageName)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) builder.setBlocking(true)
            } catch (_: Throwable) {}

            vpnInterface = builder.establish()
            val tunPfd = vpnInterface
            val fd = tunPfd?.fd ?: -1
            if (tunPfd == null || fd < 0) {
                sendStatus(false, "error:tun_failed")
                return
            }

            val controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun onEmitStatus(l: Long, s: String?): Long = 0
                override fun shutdown(): Long = 0
                override fun startup(): Long = 0
            })
            coreController = controller

            // With a cap configured the core is given one end of a socketpair and the relay shapes
            // the packets; with no cap the real tunnel fd goes straight to the core, as before.
            var fdForCore = fd
            if (Prefs.speedCapKbps > 0) {
                val opened = TrafficRelay.open(tunPfd) { Prefs.speedCapKbps * 1024L }
                if (opened != null) {
                    relay = opened
                    fdForCore = opened.coreFd
                    opened.start()
                }
            }

            var coreError: String? = null
            // Second attempt drops routing rules: geodata-backed rules are the usual reason a
            // startLoop is rejected inside the core, and a direct tunnel is better than none.
            for (config in listOf(fullConfig, V2rayConfigBuilder.withoutGeoRules(fullConfig))) {
                try {
                    controller.startLoop(config, fdForCore)
                    coreError = null
                    break
                } catch (t: Throwable) {
                    coreError = (t.message ?: t.javaClass.simpleName).take(1400)
                    try { controller.stopLoop() } catch (_: Throwable) {}
                }
            }
            if (coreError != null) {
                stopRelay()
                val friendly = if (coreError.contains("prohibited"))
                    "\u0627\u06cc\u0646 \u0644\u06cc\u0646\u06a9 VLESS \u0628\u062f\u0648\u0646 TLS \u0627\u0633\u062a \u0648 Xray \u0622\u0646 \u0631\u0627 \u0631\u062f \u0645\u06cc\u200c\u06a9\u0646\u062f. \u0633\u0631\u0648\u0631 \u062f\u06cc\u06af\u0631\u06cc \u0627\u0646\u062a\u062e\u0627\u0628 \u06a9\u0646\u06cc\u062f \u06cc\u0627 \u0644\u06cc\u0646\u06a9 \u0631\u0627 \u0628\u0627 security=tls \u0627\u0636\u0627\u0641\u0647 \u06a9\u0646\u06cc\u062f.\n\n$coreError"
                else coreError
                sendStatus(false, "error:core init failed: $friendly (geoAssets=${if (geoAssetsOk) "ok" else "missing"}, env=${if (coreEnvReady.get()) "ok" else "fail"})")
                stopTunnel(silent = true)
                return
            }

            Thread.sleep(1500)
            val ok = try { controller.isRunning } catch (_: Throwable) { false }
            running.set(ok)
            if (ok) {
                sendStatus(true, "connected")
                startStatsLoop()
            } else {
                sendStatus(false, "error:core_not_running")
                stopTunnel(silent = true)
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            running.set(false)
            val msg = (t.message ?: t.javaClass.simpleName).take(1400)
            sendStatus(false, "error:$msg")
            stopTunnel(silent = true)
        }
    }

    private fun startStatsLoop() {
        stopStatsLoop()
        statsThread = Thread {
            var nextReport = 0L
            var nextNotice = 0L
            while (running.get()) {
                try {
                    val controller = coreController
                    if (controller != null && controller.isRunning) {
                        // Each poll yields bytes transferred since the previous one, so the
                        // session totals have to be accumulated here rather than read back.
                        val (up, down) = parseTraffic(controller.queryAllOutboundTrafficStats())
                        if (up > 0 || down > 0) {
                            sessionUp += up
                            sessionDown += down
                            pendingUp += up
                            pendingDown += down
                        }
                        sendStats(sessionUp, sessionDown)
                        pushNotifSpeed(up, down)
                        val now = System.currentTimeMillis()
                        if (now >= nextReport) {
                            nextReport = now + REPORT_INTERVAL_MS
                            // An idle tunnel still has to be seen: the bot counts online users from
                            // these pings, and the fairness cap is derived from that count.
                            Thread { if (!flushUsage()) ApiClient.heartbeat() }.start()
                        }
                        // Connected is the one moment the OS will not freeze us: poll broadcasts now.
                        if (now >= nextNotice) {
                            nextNotice = now + NOTICE_INTERVAL_MS
                            Thread {
                                runCatching { Notices.check(this@NovaVpnService) }
                                // Ad notifications ride the same tick: the shade is already unlocked here.
                                runCatching { AdNotifier.check(this@NovaVpnService) }
                            }.start()
                        }
                    }
                } catch (_: Throwable) {}
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    /** The bot treats /api/v1/usage as an increment, so only clear the backlog once it lands. */
    @Synchronized
    private fun flushUsage(): Boolean {
        if (pendingUp == 0L && pendingDown == 0L) return false
        val up = pendingUp
        val down = pendingDown
        val profile = runCatching { ApiClient.reportUsage(up, down).getOrNull() }.getOrNull()
            ?: return false
        pendingUp = 0L
        pendingDown = 0L
        // A cap the admin raises or lowers while the tunnel is up takes effect on the next packet:
        // the relay reads this value every time it refills its token bucket. A 0 is a real answer
        // too (fairness switched off), so it is stored rather than ignored.
        Prefs.speedCapKbps = profile.speed_cap_kbps
        return true
    }

    private fun stopStatsLoop() {
        statsThread?.interrupt()
        statsThread = null
    }

    /**
     * QueryAllOutboundTrafficStats emits plain text, not JSON: one "tag,direction,value;" row per
     * counter, where the core's Counter.Set(0) already zeroed the value after reading it. Feeding
     * this to Gson used to yield (0,0) forever, which froze the speed labels and the quota.
     */
    private fun parseTraffic(payload: String?): Pair<Long, Long> {
        if (payload.isNullOrBlank()) return 0L to 0L
        var up = 0L
        var down = 0L
        for (row in payload.split(';')) {
            val f = row.split(',', limit = 3)
            if (f.size != 3) continue
            val tag = f[0].trim()
            if (tag.isEmpty() || tag == "block") continue
            val value = f[2].trim().toLongOrNull() ?: continue
            if (value <= 0) continue
            when (f[1].trim().lowercase()) {
                "uplink", "up" -> up += value
                "downlink", "down" -> down += value
            }
        }
        return up to down
    }

    private fun stopTunnel(silent: Boolean = false) {
        running.set(false)
        stopStatsLoop()
        try { coreController?.stopLoop() } catch (_: Throwable) {}
        coreController = null
        // The relay owns the socketpair ends, so it has to be torn down after the core let go.
        stopRelay()
        try { vpnInterface?.close() } catch (_: Throwable) {}
        vpnInterface = null
        // startTunnel's reconnect path is off-main, so it flushes inline and startTunnel can then
        // safely zero the baselines; only a main-thread teardown has to hand the POST elsewhere.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Thread { flushUsage() }.start()
        } else {
            flushUsage()
        }
        if (!silent) sendStatus(false, "disconnected")
    }

    private fun buildNotification(body: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        return NotificationCompat.Builder(this, "ayande_vpn")
            .setContentTitle(Prefs.notifTitle.ifBlank { getString(R.string.notif_connected) })
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // The shade prints the channel name above the ongoing notification, so it follows the
            // heading the admin types in the bot. Re-creating a channel with the same id updates its
            // name, which is why this runs on every connect instead of only the first one.
            val label = Prefs.notifTitle.ifBlank { getString(R.string.notif_channel) }
            val ch = NotificationChannel("ayande_vpn", label, NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        startForeground(1, buildNotification(getString(R.string.notif_desc)))
    }

    /** Live up/down rates in the ongoing notification, throttled so it does not thrash the shade. */
    private fun pushNotifSpeed(up: Long, down: Long) {
        val now = System.currentTimeMillis()
        if (now - lastNotifAt < NOTIF_INTERVAL_MS) return
        lastNotifAt = now
        val text = getString(
            R.string.notif_speeds,
            com.mitarsom.vpn.util.Fmt.perSecond(down),
            com.mitarsom.vpn.util.Fmt.perSecond(up)
        )
        if (text == lastNotifText) return
        lastNotifText = text
        runCatching { getSystemService(NotificationManager::class.java).notify(1, buildNotification(text)) }
    }

    private fun sendStatus(connected: Boolean, reason: String = "") {
        val i = Intent(ACTION_STATUS).apply {
            putExtra(EXTRA_CONNECTED, connected)
            putExtra(EXTRA_REASON, reason)
            setPackage(packageName)
        }
        sendBroadcast(i)
    }

    private fun sendStats(up: Long, down: Long) {
        val i = Intent(ACTION_STATS).apply {
            putExtra(EXTRA_UP, up)
            putExtra(EXTRA_DOWN, down)
            setPackage(packageName)
        }
        sendBroadcast(i)
    }

    /** Xray decodes this with base64 RawURLEncoding and requires exactly 32 decoded bytes. */
    private fun deviceIdString(): String {
        val raw = try {
            android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "ayande"
        } catch (_: Throwable) { "ayande" }
        return try {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        } catch (_: Throwable) {
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32))
        }
    }

    override fun onDestroy() {
        stopTunnel(silent = true)
        super.onDestroy()
    }

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    companion object {
        const val ACTION_CONNECT = "com.mitarsom.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.mitarsom.vpn.DISCONNECT"
        const val ACTION_STATUS = "com.mitarsom.vpn.STATUS"
        const val ACTION_STATS = "com.mitarsom.vpn.STATS"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_REASON = "reason"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_UP = "up"
        const val EXTRA_DOWN = "down"

        private const val MIN_GEO_SIZE = 100_000L
        private const val REPORT_INTERVAL_MS = 30_000L
        private const val NOTICE_INTERVAL_MS = 30_000L
        private const val NOTIF_INTERVAL_MS = 2_000L
        private val coreEnvReady = AtomicBoolean(false)
        private var lastInitError: String? = null
        private var geoAssetsOk = true
    }
}



