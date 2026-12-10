package com.mitarsom.vpn.ui

import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Notice
import com.mitarsom.vpn.data.Prefs

/** Bot broadcasts arrive as a heads-up notification; tapping hands the url to MainActivity. */
object Notices {
    const val EXTRA_URL = "notice_url"
    private const val CHANNEL = "ayande_notice"

    /** Newest broadcast this device has not consumed yet. Does not mark or ack anything. */
    fun fetchUnseen(): Notice? {
        val notice = runCatching { ApiClient.fetchNotice().getOrNull() }.getOrNull() ?: return null
        return notice.takeIf { it.id > Prefs.seenBroadcastId }
    }

    fun check(ctx: Context): Boolean = fetchUnseen()?.let { deliver(ctx, it) } ?: false

    /**
     * Consume the broadcast only once it is visibly on screen. Acking before showing used to burn
     * a broadcast on the server while the device never displayed it (permission denied, app killed),
     * which is why admin broadcasts looked like they "never arrived".
     */
    fun deliver(ctx: Context, notice: Notice): Boolean {
        if (!post(ctx, notice)) return false
        consume(notice)
        return true
    }

    private fun consume(notice: Notice) {
        Prefs.seenBroadcastId = maxOf(Prefs.seenBroadcastId, notice.id)
        runCatching { ApiClient.ackNotice() }
    }

    /** Fallback for devices with notifications turned off: the broadcast is shown in-app instead. */
    fun showInApp(activity: android.app.Activity, notice: Notice) {
        activity.runOnUiThread {
            if (activity.isFinishing) return@runOnUiThread
            val builder = AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.notice_title))
                .setMessage(notice.text)
            if (notice.url.isNotBlank()) {
                builder.setPositiveButton(activity.getString(R.string.adlock_open)
                ) { _, _ -> if (!Links.open(activity, notice.url)) Links.openBrowser(activity, notice.url) }
            }
            builder.setNegativeButton(android.R.string.ok, null)
            builder.setOnDismissListener { consume(notice) }
            runCatching { builder.show() }
        }
    }

    private fun flags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    private fun post(ctx: Context, notice: Notice): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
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
        return runCatching { nm.notify(notice.id, builder.build()) }.isSuccess
    }
}
