package com.mitarsom.vpn.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Notice
import com.mitarsom.vpn.data.Prefs

/** Bot broadcasts arrive as a heads-up notification; tapping hands the url to MainActivity. */
object Notices {
    const val EXTRA_URL = "notice_url"
    private const val CHANNEL = "ayande_notice"

    /** Pull the newest broadcast and raise it when this device has not seen it yet. */
    fun check(ctx: Context): Boolean {
        val notice = runCatching { ApiClient.fetchNotice().getOrNull() }.getOrNull() ?: return false
        if (notice.id <= Prefs.seenBroadcastId) return false
        Prefs.seenBroadcastId = notice.id
        runCatching { ApiClient.ackNotice() }
        show(ctx, notice)
        return true
    }

    private fun flags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    fun show(ctx: Context, notice: Notice) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL, ctx.getString(R.string.notice_title), NotificationManager.IMPORTANCE_HIGH)
            channel.description = notice.text
            nm.createNotificationChannel(channel)
        }
        val open = Intent(ctx, MainActivity::class.java).putExtra(EXTRA_URL, notice.url)
        val builder = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(ctx.getString(R.string.notice_title))
            .setContentText(notice.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(ctx, notice.id, open, flags()))
        if (notice.url.isNotBlank()) {
            builder.addAction(0, ctx.getString(R.string.adlock_open), PendingIntent.getActivity(ctx, notice.id + 1, open, flags()))
        }
        runCatching { nm.notify(notice.id, builder.build()) }
    }
}
