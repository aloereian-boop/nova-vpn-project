package com.mitarsom.vpn.ui

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.AdItem
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Prefs
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * The notification ad placement: the bot writes one ad, each phone shows it as a heads-up
 * notification exactly once, and the /ad/seen call is what the admin reads back as "sent to N
 * devices". Nothing is marked as seen before the notification is really on screen, so a phone with
 * the channel muted retries later instead of burning the campaign.
 */
object AdNotifier {

    const val EXTRA_AD_ID = "ad_id"
    private const val CHANNEL = "ayande_ads"
    private const val BASE_ID = 4200
    private const val MAX_ICON_PX = 512

    private val http by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /** Headline the admin types in the bot panel, with the built-in text as the fallback. */
    fun title(ctx: Context): String = Prefs.noticeTitle.ifBlank { ctx.getString(R.string.notice_title) }

    /** Must be called off the main thread: it does blocking HTTP. */
    fun fetch(ctx: Context): AdItem? {
        if (!Prefs.adEnabled || !Prefs.notifAdEnabled) return null
        val ad = runCatching { ApiClient.fetchAd("notification").getOrNull() }.getOrNull() ?: return null
        val blank = ad.title.isNullOrBlank() && ad.body.isNullOrBlank()
        if (blank || ad.id <= Prefs.seenAdNotifId) return null
        return ad
    }

    /** True when a notification really went out (so callers can log/report). */
    fun check(ctx: Context): Boolean = check(ctx, fetch(ctx))

    fun check(ctx: Context, ad: AdItem?): Boolean {
        ad ?: return false
        if (!post(ctx, ad)) return false
        Prefs.seenAdNotifId = maxOf(Prefs.seenAdNotifId, ad.id)
        runCatching { ApiClient.reportAdSeen(ad.id, ad.placement) }
        return true
    }

    private fun flags(): Int = PendingIntent.FLAG_UPDATE_CURRENT or
        (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    private fun post(ctx: Context, ad: AdItem): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val head = ad.title?.takeIf { it.isNotBlank() } ?: title(ctx)
        val body = ad.body?.takeIf { it.isNotBlank() } ?: head
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL, title(ctx), NotificationManager.IMPORTANCE_HIGH)
            channel.description = head
            nm.createNotificationChannel(channel)
        }
        val url = ad.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
        val open = Intent(ctx, MainActivity::class.java)
            .putExtra(Notices.EXTRA_URL, url)
            .putExtra(EXTRA_AD_ID, ad.id)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(ctx, BASE_ID + ad.id, open, flags())
        val builder = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(head)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
        if (url.isNotBlank()) builder.addAction(0, ctx.getString(R.string.adlock_open), pi)
        runCatching { downloadIcon(ad.image_url)?.let { builder.setLargeIcon(it) } }
        return runCatching { nm.notify(BASE_ID + (ad.id % 500), builder.build()) }.isSuccess
    }

    /** Hands the tap to the bot as a click, so the campaign shows clicks next to its reach. */
    fun reportClick(ctx: Context, adId: Int) {
        if (adId <= 0) return
        Thread { runCatching { ApiClient.reportAdClick(adId, "notification") } }.start()
    }

    /** Notification icons are downscaled anyway, so the bitmap is sampled while decoding. */
    private fun downloadIcon(url: String?): Bitmap? {
        val link = url?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        return runCatching {
            val req = Request.Builder().url(link).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val bytes = resp.body?.bytes() ?: return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= MAX_ICON_PX) sample *= 2
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }.getOrNull()
    }

    /** The in-app fallback path (notifications disabled): shown as a dialog instead of lost. */
    fun showInApp(activity: android.app.Activity, ad: AdItem) {
        activity.runOnUiThread {
            if (activity.isFinishing) return@runOnUiThread
            val head = ad.title?.takeIf { it.isNotBlank() } ?: title(activity)
            val builder = androidx.appcompat.app.AlertDialog.Builder(activity)
                .setTitle(head)
                .setMessage(ad.body.orEmpty())
            val url = ad.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
            if (url.isNotBlank()) {
                builder.setPositiveButton(R.string.adlock_open) { _, _ ->
                    if (!Links.open(activity, url)) Links.openBrowser(activity, url)
                }
            }
            builder.setNegativeButton(android.R.string.ok, null)
            builder.setOnDismissListener {
                Prefs.seenAdNotifId = maxOf(Prefs.seenAdNotifId, ad.id)
                Thread { runCatching { ApiClient.reportAdSeen(ad.id, ad.placement) } }.start()
            }
            runCatching { builder.show() }
        }
    }
}
