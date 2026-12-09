package com.mitarsom.vpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.mitarsom.vpn.R
import com.mitarsom.vpn.ui.MainActivity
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

    override fun onCreate() {
        super.onCreate()
        try {
            Seq.setContext(applicationContext)
            val baseDir = File(filesDir, "xray").apply { mkdirs() }
            val assetsDir = File(baseDir, "assets").apply { mkdirs() }
            Libv2ray.initCoreEnv(assetsDir.absolutePath, deviceIdString())
        } catch (e: Exception) {
            e.printStackTrace()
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
        try {
            val configJson = V2rayConfigBuilder.build(configLink)

            val builder = Builder()
                .setSession("AyandeVPN")
                .setMtu(1500)
                .addAddress("10.10.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .addDisallowedApplication(packageName)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
            } catch (_: Exception) {}

            vpnInterface = builder.establish()
            val fd = vpnInterface?.fd ?: -1
            if (fd < 0) {
                sendStatus(false, "tun_failed")
                return
            }

            val controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun onEmitStatus(l: Long, s: String?): Long = 0
                override fun shutdown(): Long = 0
                override fun startup(): Long = 0
            })
            coreController = controller
            controller.startLoop(configJson, fd)

            Thread.sleep(1500)
            val ok = controller.isRunning
            running.set(ok)
            sendStatus(ok, if (ok) "connected" else "start_failed")
            if (ok) startStatsLoop() else stopTunnel(silent = true)
        } catch (e: Exception) {
            e.printStackTrace()
            running.set(false)
            sendStatus(false, "error:${e.message?.take(80)}")
            stopTunnel(silent = true)
        }
    }

    private fun startStatsLoop() {
        stopStatsLoop()
        statsThread = Thread {
            while (running.get()) {
                try {
                    val controller = coreController
                    if (controller != null && controller.isRunning) {
                        val stats = controller.queryAllOutboundTrafficStats()
                        val (up, down) = parseTraffic(stats)
                        sendStats(up, down)
                    }
                } catch (_: Exception) {}
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun stopStatsLoop() {
        statsThread?.interrupt()
        statsThread = null
    }

    private fun parseTraffic(json: String?): Pair<Long, Long> {
        if (json.isNullOrBlank()) return 0L to 0L
        return try {
            val obj = com.google.gson.JsonParser.parseString(json).asJsonObject
            var up = 0L
            var down = 0L
            fun read(o: com.google.gson.JsonObject) {
                up += o.get("uplink")?.asLong ?: o.get("up")?.asLong ?: 0L
                down += o.get("downlink")?.asLong ?: o.get("down")?.asLong ?: 0L
            }
            if (obj.has("proxy") && obj.get("proxy").isJsonObject) {
                read(obj.getAsJsonObject("proxy"))
            } else {
                for ((_, v) in obj.entrySet()) {
                    if (v.isJsonObject) read(v.asJsonObject)
                }
            }
            // sometimes top-level
            if (up == 0L && down == 0L && (obj.has("uplink") || obj.has("downlink"))) read(obj)
            up to down
        } catch (_: Exception) {
            try {
                val up = Regex("\"uplink\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLong() ?: 0L
                val down = Regex("\"downlink\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toLong() ?: 0L
                up to down
            } catch (_: Exception) { 0L to 0L }
        }
    }

    private fun stopTunnel(silent: Boolean = false) {
        running.set(false)
        stopStatsLoop()
        try { coreController?.stopLoop() } catch (_: Exception) {}
        coreController = null
        try { vpnInterface?.close() } catch (_: Exception) {}
        vpnInterface = null
        if (!silent) sendStatus(false, "disconnected")
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val channelId = "ayande_vpn"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle(getString(R.string.notif_connected))
            .setContentText(getString(R.string.notif_desc))
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(1, notif)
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

    private fun deviceIdString(): String {
        return try {
            android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "ayande"
        } catch (_: Exception) { "ayande" }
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
    }
}

