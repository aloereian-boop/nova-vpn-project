package com.mitarsom.vpn.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import coil.load
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.AdItem
import com.mitarsom.vpn.data.AdReward
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.CrashReporter
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.Theming
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The full-screen ad that pays volume. Two kinds exist and they behave differently on purpose:
 *
 *  - a Google ad is an AdMob interstitial, and the reward is claimed when the SDK reports the screen
 *    was dismissed;
 *  - a manual ad is ours, so the whole screen is the advertiser's image and any tap hands the user to
 *    Telegram (that is what the admin asked for). The countdown keeps running while Telegram is in
 *    front, so coming back is enough to collect.
 *
 * Whether the watch was long enough, and how much it is worth, is decided by the bot -- this file can
 * only ask.
 */
object AdWall {

    private const val PLACEMENT = "connect_full"
    private const val MIN_WATCH_MS = 15_000L

    /** reason is "" when an ad really was shown; otherwise a string resource to toast. */
    fun watch(activity: Activity, onDone: (reason: Int, reward: AdReward?) -> Unit) {
        if (!Prefs.adEnabled) return deliver(activity, onDone, R.string.reward_off, null)
        Thread {
            val ad = runCatching { ApiClient.fetchAd(PLACEMENT).getOrNull() }.getOrNull()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (ad == null) deliver(activity, onDone, R.string.no_ad_now, null)
                else if (ad.type.equals("google", ignoreCase = true)) showGoogle(activity, ad, onDone)
                else showManual(activity, ad, onDone)
            }
        }.start()
    }

    private fun deliver(activity: Activity, onDone: (Int, AdReward?) -> Unit, reason: Int, reward: AdReward?) {
        runCatching { activity.runOnUiThread { onDone(reason, reward) } }
    }

    private fun claim(activity: Activity, adId: Int, watchedMs: Long, onDone: (Int, AdReward?) -> Unit) {
        Thread {
            val r = runCatching { ApiClient.claimAdReward(adId, PLACEMENT, watchedMs) }
                .getOrNull()?.getOrNull()
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                when {
                    r == null -> onDone(R.string.reward_failed, null)
                    r.error.isNotEmpty() || r.grantedGb <= 0.0 ->
                        onDone(
                            when (r.error) {
                                "cap" -> R.string.reward_capped
                                "too_short" -> R.string.reward_short
                                "off" -> R.string.reward_off
                                "no_ad" -> R.string.no_ad_now
                                else -> R.string.reward_failed
                            }, r
                        )
                    else -> onDone(0, r)
                }
            }
        }.start()
    }

    // ---------- google ----------

    private fun showGoogle(activity: Activity, ad: AdItem, onDone: (Int, AdReward?) -> Unit) {
        val unit = ad.admob_unit_id?.takeIf { it.isNotBlank() } ?: "ca-app-pub-3940256099942544/1033173712"
        val shownAt = AtomicLong(0L)
        val handled = AtomicBoolean(false)
        runCatching {
            com.google.android.gms.ads.MobileAds.initialize(activity) {}
            com.google.android.gms.ads.interstitial.InterstitialAd.load(
                activity, unit, com.google.android.gms.ads.AdRequest.Builder().build(),
                object : com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback() {
                    override fun onAdLoaded(full: com.google.android.gms.ads.interstitial.InterstitialAd) {
                        full.fullScreenContentCallback =
                            object : com.google.android.gms.ads.FullScreenContentCallback() {
                                override fun onAdDismissedFullScreenContent() {
                                    if (!handled.compareAndSet(false, true)) return
                                    claim(activity, ad.id, System.currentTimeMillis() - shownAt.get(), onDone)
                                }

                                override fun onAdFailedToShowFullScreenContent(e: com.google.android.gms.ads.AdError) {
                                    if (!handled.compareAndSet(false, true)) return
                                    CrashReporter.note(activity, "interstitial show", RuntimeException(e.message))
                                    showManual(activity, ad, onDone)
                                }
                            }
                        shownAt.set(System.currentTimeMillis())
                        runCatching { full.show(activity) }.onFailure {
                            if (handled.compareAndSet(false, true)) showManual(activity, ad, onDone)
                        }
                    }

                    override fun onAdFailedToLoad(error: com.google.android.gms.ads.LoadAdError) {
                        if (!handled.compareAndSet(false, true)) return
                        CrashReporter.note(activity, "interstitial load", RuntimeException(error.message))
                        // No inventory is not the user's problem: the campaign itself still plays.
                        showManual(activity, ad, onDone)
                    }
                }
            )
        }.onFailure {
            CrashReporter.note(activity, "interstitial", it)
            showManual(activity, ad, onDone)
        }
    }

    // ---------- manual / telegram ----------

    private fun showManual(activity: Activity, ad: AdItem, onDone: (Int, AdReward?) -> Unit) {
        runCatching {
            val dialog = Dialog(activity)
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val density = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()

            val root = FrameLayout(activity).apply {
                setBackgroundColor(Color.argb(242, 6, 10, 18))
                isClickable = true
            }
            val image = ImageView(activity).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(330))
            }
            val column = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(18), dp(20), dp(18))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
                )
            }
            val title = TextView(activity).apply {
                text = ad.title.orEmpty()
                setTextColor(Theming.attr(activity, R.attr.appText, Color.WHITE))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
            }
            val body = TextView(activity).apply {
                text = ad.body.orEmpty()
                setTextColor(Theming.attr(activity, R.attr.appTextMuted, 0xFF9FB3D1.toInt()))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(4), 0, 0)
            }
            val hint = TextView(activity).apply {
                text = activity.getString(R.string.ad_watch_hint)
                setTextColor(Theming.attr(activity, R.attr.appAccent, 0xFF4DD6FF.toInt()))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(14), 0, 0)
            }
            val open = TextView(activity).apply {
                text = activity.getString(R.string.adlock_open)
                gravity = Gravity.CENTER
                setTextColor(Theming.attr(activity, R.attr.appText, Color.WHITE))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                background = ContextCompat.getDrawable(activity, R.drawable.bg_button_primary)
                setPadding(0, dp(13), 0, dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(14) }
            }
            column.addView(title)
            column.addView(body)
            column.addView(hint)
            column.addView(open)
            root.addView(image)
            root.addView(column)
            dialog.setContentView(root)
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            dialog.setCancelable(true)

            val startedAt = System.currentTimeMillis()
            val settled = AtomicBoolean(false)
            // Dismiss and the claim callback both land here; the caller must be told exactly once.
            fun finish(reason: Int, reward: AdReward?) {
                if (!settled.compareAndSet(false, true)) return
                runCatching { if (dialog.isShowing) dialog.dismiss() }
                onDone(reason, reward)
            }
            val url = ad.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
            val ticker = object : Runnable {
                override fun run() {
                    val left = MIN_WATCH_MS - (System.currentTimeMillis() - startedAt)
                    if (left > 0) {
                        hint.text = activity.getString(R.string.ad_watch_in, (left / 1000L).toInt() + 1)
                        root.postDelayed(this, 500L)
                    } else {
                        hint.text = activity.getString(R.string.ad_collect)
                    }
                }
            }

            // Any tap on a Telegram campaign goes straight to Telegram; ours only opens on the button.
            val goTelegram: () -> Unit = {
                if (url.isNotBlank()) {
                    // Off the main thread: a click counter must never be a NetworkOnMainThread crash.
                    Thread { runCatching { ApiClient.reportAdClick(ad.id, PLACEMENT) } }.start()
                    runCatching { Links.open(activity, url) }
                }
            }
            root.setOnClickListener { goTelegram() }
            image.setOnClickListener { goTelegram() }
            open.setOnClickListener {
                val waited = System.currentTimeMillis() - startedAt
                if (waited < MIN_WATCH_MS) {
                    goTelegram()
                    Toast.makeText(activity, activity.getString(R.string.ad_watch_in, ((MIN_WATCH_MS - waited) / 1000L).toInt() + 1),
                        Toast.LENGTH_SHORT).show()
                } else {
                    open.isEnabled = false
                    claim(activity, ad.id, waited) { reason, reward -> finish(reason, reward) }
                }
            }
            dialog.setOnShowListener { root.post(ticker) }
            dialog.setOnDismissListener {
                root.removeCallbacks(ticker)
                finish(R.string.reward_short, null)
            }
            if (!activity.isFinishing && !activity.isDestroyed) dialog.show()

            val pic = ad.image_url?.takeIf { it.isNotBlank() }
            if (pic != null) runCatching { image.load(pic) } else image.visibility = View.GONE
        }.onFailure {
            CrashReporter.note(activity, "ad wall", it)
            onDone(R.string.reward_failed, null)
        }
    }
}
