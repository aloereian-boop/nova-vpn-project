package com.mitarsom.vpn.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import coil.load
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.databinding.ActivityAdLockBinding

/**
 * Full screen ad used as a gate for connect / disconnect.
 * It only closes after the user actually opened the channel link and came back to the app.
 */
class AdLockActivity : AppCompatActivity() {

    private lateinit var b: ActivityAdLockBinding
    private var link = ""
    private var waitingForReturn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityAdLockBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val body = intent.getStringExtra(EXTRA_BODY).orEmpty()
        val image = intent.getStringExtra(EXTRA_IMAGE)
        link = intent.getStringExtra(EXTRA_URL).orEmpty().trim()
        val heading = getString(
            if (intent.getStringExtra(EXTRA_MODE) == MODE_DISCONNECT) R.string.adlock_heading_disconnect
            else R.string.adlock_heading_connect
        )

        b.tvAdLockHeading.text = heading
        b.tvAdLockTitle.visibility = if (title.isBlank()) View.GONE else View.VISIBLE
        b.tvAdLockTitle.text = title
        b.tvAdLockBody.visibility = if (body.isBlank()) View.GONE else View.VISIBLE
        b.tvAdLockBody.text = body
        if (!image.isNullOrBlank()) {
            b.ivAdLock.visibility = View.VISIBLE
            b.ivAdLock.load(image)
        } else b.ivAdLock.visibility = View.GONE

        b.btnAdLock.text = if (link.isBlank()) getString(R.string.adlock_ok) else getString(R.string.adlock_open)
        b.btnAdLock.setOnClickListener { openLink() }
        b.tvAdLockSkip.visibility = if (link.isBlank()) View.GONE else View.VISIBLE

        b.cardAdLock.alpha = 0f
        b.cardAdLock.translationY = 90f
        b.cardAdLock.animate().alpha(1f).translationY(0f).setDuration(420).start()
        b.root.alpha = 0f
        b.root.animate().alpha(1f).setDuration(260).start()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (waitingForReturn || link.isBlank()) finishOk()
                else Toast.makeText(this@AdLockActivity, R.string.adlock_wait, Toast.LENGTH_SHORT).show()
            }
        })

        if (link.isBlank()) b.btnAdLock.postDelayed({ if (!isFinishing) finishOk() }, 2500)
    }

    private fun openLink() {
        if (link.isBlank()) { finishOk(); return }
        val uri = if (link.startsWith("http") || link.startsWith("tg://")) link
        else "https://t.me/" + link.removePrefix("@").trim('/')
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
            waitingForReturn = true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.adlock_no_app, Toast.LENGTH_SHORT).show()
            finishOk()
        } catch (_: Exception) {
            finishOk()
        }
    }

    override fun onResume() {
        super.onResume()
        if (waitingForReturn) finishOk()
    }

    private fun finishOk() {
        setResult(RESULT_OK)
        finish()
        overridePendingTransition(0, R.anim.ad_lock_fade_out)
    }

    override fun onDestroy() {
        val adId = intent.getIntExtra(EXTRA_AD_ID, 0)
        if (adId > 0) {
            val placement = intent.getStringExtra(EXTRA_PLACEMENT) ?: ""
            // lifecycleScope is already cancelled here, so report from a plain thread.
            Thread { runCatching { ApiClient.reportAdClick(adId, placement) } }.start()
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
