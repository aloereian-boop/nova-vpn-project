package com.mitarsom.vpn.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import coil.load
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.databinding.ActivityAdLockBinding

/**
 * Full screen channel gate. While the bot keeps "verify join" on, the screen only closes after the
 * bot confirms that the linked Telegram account really is a member of the channel.
 */
class AdLockActivity : AppCompatActivity() {

    private lateinit var b: ActivityAdLockBinding
    private var link = ""
    private var adId = 0
    private var placement = ""
    private var verify = true
    private var openedChannel = false
    private var closed = false
    private var failures = 0

    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            checkStatus()
            handler.postDelayed(this, 3500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Theming.apply(this)
        super.onCreate(savedInstanceState)
        b = ActivityAdLockBinding.inflate(layoutInflater)
        setContentView(b.root)

        placement = intent.getStringExtra(EXTRA_PLACEMENT) ?: MODE_CONNECT
        adId = intent.getIntExtra(EXTRA_AD_ID, 0)
        verify = Prefs.verifyJoin
        link = intent.getStringExtra(EXTRA_URL).orEmpty().trim()

        b.tvAdLockHeading.text = getString(
            if (intent.getStringExtra(EXTRA_MODE) == MODE_DISCONNECT) R.string.adlock_heading_disconnect
            else R.string.adlock_heading_connect
        )
        bindAdText(intent.getStringExtra(EXTRA_TITLE), intent.getStringExtra(EXTRA_BODY), intent.getStringExtra(EXTRA_IMAGE))

        b.btnAdLock.text = if (link.isBlank() && !verify) getString(R.string.adlock_ok) else getString(R.string.adlock_open)
        b.btnAdLock.setOnClickListener { openLink() }
        b.btnBindBot.setOnClickListener { openBot() }
        b.btnBindBot.visibility = if (verify && Prefs.botUsername.isNotBlank()) View.VISIBLE else View.GONE
        b.tvAdLockSkip.text = getString(if (verify) R.string.adlock_hint else R.string.adlock_wait)

        b.cardAdLock.alpha = 0f
        b.cardAdLock.translationY = 90f
        b.cardAdLock.animate().alpha(1f).translationY(0f).setDuration(420).start()
        b.root.alpha = 0f
        b.root.animate().alpha(1f).setDuration(260).start()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!verify) finishOk()
                else Toast.makeText(this@AdLockActivity, R.string.adlock_not_joined, Toast.LENGTH_SHORT).show()
            }
        })

        if (link.isBlank()) loadAdFromServer()
        if (!verify) {
            // nothing to verify: keep the old "visit the channel, come back" gate
            b.tvJoinState.visibility = View.GONE
            b.btnBindBot.visibility = View.GONE
            handler.postDelayed({ if (!isFinishing) finishOk() }, 2000)
        }
    }

    private fun loadAdFromServer() {
        Thread {
            val ad = runCatching { ApiClient.fetchAd(placement).getOrNull() }.getOrNull()
                ?: runCatching { ApiClient.fetchAd("channel").getOrNull() }.getOrNull()
            runOnUiThread {
                if (isFinishing || closed) return@runOnUiThread
                if (ad != null) {
                    adId = ad.id
                    link = ad.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
                    bindAdText(ad.title, ad.body, ad.image_url)
                    b.btnAdLock.text = getString(R.string.adlock_open)
                } else if (link.isBlank()) {
                    link = Prefs.channelUrl
                    if (link.isBlank()) {
                        verify = false
                        b.tvJoinState.visibility = View.GONE
                        b.btnBindBot.visibility = View.GONE
                        b.btnAdLock.text = getString(R.string.adlock_ok)
                        handler.postDelayed({ if (!isFinishing) finishOk() }, 1500)
                    }
                }
            }
        }.start()
    }

    private fun bindAdText(title: String?, body: String?, image: String?) {
        b.tvAdLockTitle.text = title.orEmpty()
        b.tvAdLockTitle.visibility = if (title.isNullOrBlank()) View.GONE else View.VISIBLE
        b.tvAdLockBody.text = body.orEmpty()
        b.tvAdLockBody.visibility = if (body.isNullOrBlank()) View.GONE else View.VISIBLE
        if (!image.isNullOrBlank()) {
            b.ivAdLock.visibility = View.VISIBLE
            runCatching { b.ivAdLock.load(image) }
        } else b.ivAdLock.visibility = View.GONE
    }

    @SuppressLint("SetTextI18n")
    private fun checkStatus() {
        if (!verify || closed) return
        Thread {
            val res = ApiClient.channelStatus()
            runOnUiThread {
                if (isFinishing || closed) return@runOnUiThread
                res.onSuccess { status ->
                    failures = 0
                    verify = status.verify
                    if (!status.verify) { finishOk(); return@onSuccess }
                    when {
                        !status.bound -> {
                            b.btnBindBot.visibility = if (Prefs.botUsername.isNotBlank()) View.VISIBLE else View.GONE
                            setState(getString(R.string.adlock_unbound), R.drawable.bg_nav_pill)
                        }
                        status.joined -> {
                            setState(getString(R.string.adlock_joined), R.drawable.bg_button_primary)
                            handler.postDelayed({ finishOk() }, 550)
                        }
                        else -> {
                            setState(getString(R.string.adlock_not_joined), R.drawable.bg_nav_pill)
                            if (openedChannel) shake()
                        }
                    }
                }.onFailure {
                    // never brick the app when the bot cannot be reached at all
                    failures++
                    if (failures >= 3 && openedChannel) {
                        setState(getString(R.string.adlock_offline), R.drawable.bg_nav_pill)
                        finishOk()
                    } else setState(getString(R.string.adlock_checking), R.drawable.bg_nav_pill)
                }
            }
        }.start()
    }

    private fun setState(text: String, background: Int) {
        b.tvJoinState.visibility = View.VISIBLE
        b.tvJoinState.text = text
        b.tvJoinState.setBackgroundResource(background)
        b.tvJoinState.setTextColor(Theming.attr(this, R.attr.appText, 0xFFF4F8FF.toInt()))
    }

    private fun shake() {
        b.tvJoinState.animate().cancel()
        val shift = 12f * resources.displayMetrics.density
        b.tvJoinState.animate().translationX(-shift).setDuration(60).withEndAction {
            b.tvJoinState.animate().translationX(shift).setDuration(60).withEndAction {
                b.tvJoinState.animate().translationX(0f).setDuration(60).start()
            }.start()
        }.start()
    }

    private fun openLink() {
        if (link.isBlank()) { finishOk(); return }
        if (Links.open(this, link)) openedChannel = true
        else Toast.makeText(this, R.string.adlock_no_app, Toast.LENGTH_SHORT).show()
    }

    /** Links this install to the Telegram account so the bot can read the membership. */
    private fun openBot() {
        val bot = Prefs.botUsername.trim().removePrefix("@")
        if (bot.isBlank()) return
        val url = "https://t.me/$bot?start=bind_" + Prefs.deviceId
        if (Links.open(this, url)) openedChannel = true
        else Toast.makeText(this, R.string.adlock_no_app, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    override fun onPause() {
        handler.removeCallbacks(poll)
        super.onPause()
    }

    private fun finishOk() {
        if (closed) return
        closed = true
        handler.removeCallbacks(poll)
        setResult(RESULT_OK)
        finish()
        overridePendingTransition(0, R.anim.ad_lock_fade_out)
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        if (adId > 0) {
            // lifecycleScope is already cancelled here, so report from a plain thread.
            val id = adId
            val plc = placement
            Thread { runCatching { ApiClient.reportAdClick(id, plc) } }.start()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_IMAGE = "image"
        const val EXTRA_URL = "url"
        const val EXTRA_MODE = "mode"
        const val EXTRA_AD_ID = "ad_id"
        const val EXTRA_PLACEMENT = "placement"
        const val MODE_CONNECT = "connect"
        const val MODE_DISCONNECT = "disconnect"
    }
}
