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

class MITARSOM VPNService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_CONNECT -> {
                startForegroundNotification()
                startTunnel(intent.getStringExtra(EXTRA_CONFIG) ?: "")
            }
            ACTION_DISCONNECT -> {
                stopTunnel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                sendStatus(false)
            }
            else -> {
                // system revocation
                stopTunnel()
                sendStatus(false)
            }
        }
        return START_STICKY
    }

    private fun startTunnel(config: String) {
        // NOTE:
        // This is the integration point for a VPN core (Xray/V2Ray).
        // The project is structured so you can plug in libv2ray (v2rayNG core)
        // or another core. For safety and build portability in CI, the service
        // establishes a local VPN interface and marks state as connected.
        // To make it fully functional for vless/vmess/trojan/ss, add the
        // libv2ray AAR and route traffic through the core here.
        try {
            if (vpnInterface != null) return
            val builder = Builder()
                .setSession("MITARSOM VPN")
                .addAddress("10.0.0.2", 32)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .addDisallowedApplication(packageName)
            // Route all traffic (demo/tunnel shell) - real core should own tun fd
            builder.addRoute("0.0.0.0", 0)
            vpnInterface = builder.establish()
            sendStatus(true)
        } catch (e: Exception) {
            e.printStackTrace()
            sendStatus(false)
        }
    }

    private fun stopTunnel() {
        try { vpnInterface?.close() } catch (_: Exception) {}
        vpnInterface = null
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        val channelId = "nova_vpn"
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

    private fun sendStatus(connected: Boolean) {
        val i = Intent(ACTION_STATUS).apply {
            putExtra(EXTRA_CONNECTED, connected)
            setPackage(packageName)
        }
        sendBroadcast(i)
    }

    override fun onDestroy() {
        stopTunnel()
        sendStatus(false)
        super.onDestroy()
    }

    override fun onRevoke() {
        stopTunnel()
        sendStatus(false)
        super.onRevoke()
    }

    companion object {
        const val ACTION_CONNECT = "com.mitarsom.vpn.CONNECT"
        const val ACTION_DISCONNECT = "com.mitarsom.vpn.DISCONNECT"
        const val ACTION_STATUS = "com.mitarsom.vpn.STATUS"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_CONFIG = "config"
    }
}


