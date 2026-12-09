package com.mitarsom.vpn.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import coil.load
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.JoinStatus
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.databinding.ActivityAdLockBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AdLockActivity : AppCompatActivity() {

    private lateinit var b: ActivityAdLockBinding
    private var link = ""
    private var verifiedChannelLink = ""
    private var botUsername = ""
    private var adId = 0
    private var placement = ""
    private var openedChannel = false
    private var closed = false

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.mitarsom.vpn.data.LocaleCtx.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Theming.apply(this)
        super.onCreate(savedInstanceState)
        b = ActivityAdLockBinding.inflate(layoutInflater)
        setContentView(b.root)

        placement = intent.getStringExtra(EXTRA_PLACEMENT) ?: "connect_full"
        adId = intent.getIntExtra(EXTRA_AD_ID, 0)
        link = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
        botUsername = Prefs.botUsername

        b.tvAdLockHeading.setText(
            if (placement == "disconnect_full") R.string.adlock_heading_disconnect
            else R.string.adlock_heading_connect
        )
        bindAdText(intent.getStringExtra(EXTRA_TITLE), intent.getStringExtra(EXTRA_BODY), intent.getStringExtra(EXTRA_IMAGE))
        b.btnAdLock.setText(R.string.adlock_open)
        b.btnAdLock.setOnClickListener { openLink() }
        b.btnBindBot.setOnClickListener { openBot() }
        b.btnBindBot.visibility = if (botUsername.isNotBlank()) View.VISIBLE else View.GONE
        b.tvAdLockSkip.setText(R.string.adlock_hint)
        setState(R.string.adlock_checking)

        b.cardAdLock.alpha = 0f
        b.cardAdLock.translationY = 90f
        b.cardAdLock.animate().alpha(1f).translationY(0f).setDuration(420).start()
        b.root.alpha = 0f
        b.root.animate().alpha(1f).setDuration(260).start()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                Toast.makeText(this@AdLockActivity, R.string.adlock_locked, Toast.LENGTH_SHORT).show()
            }
        })

        loadAdFromServer()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive && !closed) {
                    val result = withContext(Dispatchers.IO) { ApiClient.channelStatus() }
                    if (isFinishing || closed) break
                    result.onSuccess { showStatus(it) }
                        .onFailure { setState(R.string.adlock_offline) }
                    delay(3500)
                }
            }
        }
    }

    private fun loadAdFromServer() {
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) {
                ApiClient.fetchAd(placement).getOrNull() ?: ApiClient.fetchAd("channel").getOrNull()
            } ?: return@launch
            if (isFinishing || closed) return@launch
            adId = ad.id
            if (verifiedChannelLink.isBlank()) {
                link = ad.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
            }
            bindAdText(ad.title, ad.body, ad.image_url)
        }
    }

    private fun bindAdText(title: String?, body: String?, image: String?) {
        b.tvAdLockTitle.text = title.orEmpty()
        b.tvAdLockTitle.visibility = if (title.isNullOrBlank()) View.GONE else View.VISIBLE
        b.tvAdLockBody.text = body.orEmpty()
        b.tvAdLockBody.visibility = if (body.isNullOrBlank()) View.GONE else View.VISIBLE
        if (!image.isNullOrBlank()) {
            b.ivAdLock.visibility = View.VISIBLE
            b.ivAdLock.load(image)
        } else b.ivAdLock.visibility = View.GONE
    }

    private fun showStatus(status: JoinStatus) {
        verifiedChannelLink = status.channel.takeIf { it.isNotBlank() }?.let { "https://t.me/$it" }.orEmpty()
        if (verifiedChannelLink.isNotBlank()) link = verifiedChannelLink
        if (status.botUsername.isNotBlank()) botUsername = status.botUsername
        b.btnBindBot.visibility = if (!status.bound && botUsername.isNotBlank()) View.VISIBLE else View.GONE
        when {
            status.canProceed -> {
                setState(R.string.adlock_joined)
                finishOk()
            }
            status.reason == "channel_not_configured" -> setState(R.string.adlock_config_error)
            status.reason == "bot_not_admin" -> setState(R.string.adlock_bot_not_admin)
            status.reason == "bot_offline" || status.reason.startsWith("check_error") -> setState(R.string.adlock_offline)
            !status.bound -> setState(R.string.adlock_unbound)
            else -> {
                setState(R.string.adlock_not_joined)
                if (openedChannel) shake()
            }
        }
    }

    private fun setState(text: Int) {
        b.tvJoinState.visibility = View.VISIBLE
        b.tvJoinState.setText(text)
        b.tvJoinState.setBackgroundResource(R.drawable.bg_nav_pill)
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
        if (link.isBlank()) {
            setState(R.string.adlock_config_error)
            return
        }
        if (Links.open(this, link)) openedChannel = true
        else Toast.makeText(this, R.string.adlock_no_app, Toast.LENGTH_SHORT).show()
    }

    private fun openBot() {
        val bot = botUsername.trim().removePrefix("@")
        if (bot.isBlank()) {
            setState(R.string.adlock_config_error)
            return
        }
        val url = "https://t.me/$bot?start=bind_" + Prefs.deviceId
        if (!Links.open(this, url)) Toast.makeText(this, R.string.adlock_no_app, Toast.LENGTH_SHORT).show()
    }

    private fun finishOk() {
        if (closed) return
        closed = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_PLACEMENT, placement))
        finish()
        overridePendingTransition(0, R.anim.ad_lock_fade_out)
    }

    override fun onDestroy() {
        if (adId > 0 && openedChannel) {
            val id = adId
            val plc = placement
            Thread { ApiClient.reportAdClick(id, plc) }.start()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_IMAGE = "image"
        const val EXTRA_URL = "url"
        const val EXTRA_AD_ID = "ad_id"
        const val EXTRA_PLACEMENT = "placement"
    }
}
