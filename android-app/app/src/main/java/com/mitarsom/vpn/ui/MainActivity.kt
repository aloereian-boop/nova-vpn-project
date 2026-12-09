package com.mitarsom.vpn.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.AnticipateInterpolator
import android.view.animation.CycleInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.MobileAds
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.AdItem
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.databinding.ActivityMainBinding
import com.mitarsom.vpn.vpn.NovaVpnService
import com.mitarsom.vpn.vpn.V2rayConfigBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libv2ray.Libv2ray
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var isConnected = false
    private var pulseAnim: ObjectAnimator? = null
    private var dashAnim: ObjectAnimator? = null
    private var breathAnim: ObjectAnimator? = null
    private var pendingAction: String = ACTION_NONE
    private var currentTopAd: AdItem? = null
    private var currentHeadAd: AdItem? = null
    private var lastUp: Long = 0L
    private var lastDown: Long = 0L
    private var lastStatsAt: Long = 0L

    private val vpnPrepareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService()
        } else {
            Toast.makeText(this, R.string.vpn_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val serverPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            updateSelectedServerUi()
        }
    }

    private val adGateLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        when (pendingAction) {
            ACTION_CONNECT -> prepareAndConnect()
            ACTION_RECONNECT -> prepareAndConnect()
        }
        pendingAction = ACTION_NONE
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NovaVpnService.ACTION_STATUS -> {
                    val connected = intent.getBooleanExtra(NovaVpnService.EXTRA_CONNECTED, false)
                    val reason = intent.getStringExtra(NovaVpnService.EXTRA_REASON) ?: ""
                    if (!connected && reason.startsWith("error")) {
                        setConnectedUi(false)
                        showErrorDialog(reason.removePrefix("error:"))
                    } else {
                        setConnectedUi(connected)
                    }
                }
                NovaVpnService.ACTION_STATS -> {
                    val up = intent.getLongExtra(NovaVpnService.EXTRA_UP, 0L)
                    val down = intent.getLongExtra(NovaVpnService.EXTRA_DOWN, 0L)
                    updateSpeed(up, down)
                }
            }
        }
    }

    override fun attachBaseContext(newBase: Context) {
        val lang = try {
            val sp = newBase.getSharedPreferences("nova_prefs", Context.MODE_PRIVATE)
            sp.getString("lang", "fa") ?: "fa"
        } catch (_: Exception) { "fa" }
        val locale = Locale(lang)
        Locale.setDefault(locale)
        val config = newBase.resources.configuration
        config.setLocale(locale)
        config.setLayoutDirection(locale)
        super.attachBaseContext(newBase.createConfigurationContext(config))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        updateSelectedServerUi()
        setupClicks()
        registerStatusReceiver()
        initAds()
        refreshFromServer()
        animateEntrance()
    }

    private fun setupClicks() {
        b.btnConnect.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            if (isConnected) disconnectFlow() else connectFlow()
        }
        b.cardServer.setOnClickListener {
            serverPicker.launch(Intent(this, ServersActivity::class.java))
        }
        b.btnLang.setOnClickListener {
            Prefs.lang = if (Prefs.lang == "fa") "en" else "fa"
            recreate()
        }
        b.btnLang.setOnLongClickListener {
            showApiDialog(); true
        }
        b.tvPing.setOnClickListener { measurePing() }
        b.adBannerContainer.setOnClickListener { openAd(currentTopAd) }
        b.adTopContainer.setOnClickListener { openAd(currentHeadAd) }
    }

    private fun openAd(ad: AdItem?) {
        val url = ad?.click_url?.takeIf { it.isNotBlank() } ?: return
        Links.open(this, url)
        lifecycleScope.launch(Dispatchers.IO) { ApiClient.reportAdClick(ad.id, ad.placement) }
    }

    private fun registerStatusReceiver() {
        val filter = IntentFilter().apply {
            addAction(NovaVpnService.ACTION_STATUS)
            addAction(NovaVpnService.ACTION_STATS)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    private fun initAds() {
        try { MobileAds.initialize(this) {} } catch (_: Exception) {}
    }

    private fun refreshFromServer() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { ApiClient.register() }
            val profile = withContext(Dispatchers.IO) { ApiClient.fetchProfile() }
            profile.onSuccess { p ->
                val used = p.used_bytes
                val quota = p.quota_bytes.coerceAtLeast(1)
                val remaining = p.remaining_bytes.coerceAtLeast(0)
                b.tvUsed.text = formatBytes(used)
                b.tvRemaining.text = formatBytes(remaining)
                val pct = ((used.toDouble() / quota.toDouble()) * 100).toInt().coerceIn(0, 100)
                animateProgress(pct)
            }.onFailure {
                Toast.makeText(this@MainActivity, getString(R.string.error_api), Toast.LENGTH_SHORT).show()
            }
            loadTopAd()
            loadHeadAd()
            if (Prefs.selectedServerConfig.isBlank()) {
                val servers = withContext(Dispatchers.IO) { ApiClient.fetchServers() }
                servers.onSuccess { list ->
                    val first = list.firstOrNull()
                    if (first != null) {
                        Prefs.selectedServerId = first.id
                        Prefs.selectedServerName = "${first.flag ?: ""} ${first.name}".trim()
                        Prefs.selectedServerConfig = first.config
                        Prefs.selectedServerProtocol = first.protocol
                        updateSelectedServerUi()
                    }
                }
            }
        }
    }

    private fun loadTopAd() {
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) { ApiClient.fetchAd("bottom") }.getOrNull() ?: return@launch
            currentTopAd = ad
            b.adBannerContainer.visibility = View.VISIBLE
            renderAd(ad, b.adTitle, b.adBody, b.adImage, b.admobBannerFrame)
        }
    }

    private fun loadHeadAd() {
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) { ApiClient.fetchAd("top") }.getOrNull() ?: return@launch
            currentHeadAd = ad
            b.adTopContainer.visibility = View.VISIBLE
            renderAd(ad, b.adTopTitle, b.adTopBody, b.adTopImage, b.admobTopFrame)
        }
    }

    private fun renderAd(ad: AdItem, title: android.widget.TextView, body: android.widget.TextView,
                         image: android.widget.ImageView, frame: android.widget.FrameLayout) {
        if (ad.type == "google") {
            title.visibility = View.GONE
            body.visibility = View.GONE
            image.visibility = View.GONE
            frame.visibility = View.VISIBLE
            try {
                val adView = AdView(this)
                adView.setAdSize(AdSize.BANNER)
                adView.adUnitId = ad.admob_unit_id ?: "ca-app-pub-3940256099942544/6300978111"
                frame.removeAllViews()
                frame.addView(adView)
                adView.loadAd(AdRequest.Builder().build())
            } catch (_: Exception) { }
        } else {
            frame.visibility = View.GONE
            title.visibility = View.VISIBLE
            title.text = ad.title ?: getString(R.string.sponsored)
            if (!ad.body.isNullOrBlank()) {
                body.visibility = View.VISIBLE
                body.text = ad.body
            } else body.visibility = View.GONE
            if (!ad.image_url.isNullOrBlank()) {
                image.visibility = View.VISIBLE
                image.load(ad.image_url)
            } else image.visibility = View.GONE
        }
    }

    private fun updateSelectedServerUi() {
        val name = Prefs.selectedServerName
        b.tvSelectedServer.text = if (name.isBlank()) getString(R.string.no_server) else name
    }

    private fun measurePing() {
        val config = Prefs.selectedServerConfig
        if (config.isBlank()) {
            Toast.makeText(this, R.string.choose_server, Toast.LENGTH_SHORT).show()
            return
        }
        b.tvPing.text = "Ping: ..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = V2rayConfigBuilder.build(config)
                    Libv2ray.measureOutboundDelay(json, "https://www.google.com/generate_204")
                }
            }
            result.onSuccess { delay ->
                b.tvPing.text = if (delay > 0) "Ping: ${delay} ms" else "Ping: timeout"
            }.onFailure {
                b.tvPing.text = "Ping: error"
            }
        }
    }

    private fun connectFlow() {
        if (Prefs.selectedServerConfig.isBlank()) {
            Toast.makeText(this, R.string.choose_server, Toast.LENGTH_SHORT).show()
            serverPicker.launch(Intent(this, ServersActivity::class.java))
            return
        }
        playTap(b.btnConnect)
        lifecycleScope.launch {
            val p = withContext(Dispatchers.IO) { ApiClient.fetchProfile() }.getOrNull()
            if (p != null) {
                if (p.is_blocked == 1) {
                    Toast.makeText(this@MainActivity, R.string.blocked, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (p.remaining_bytes <= 0 && p.quota_bytes > 0) {
                    Toast.makeText(this@MainActivity, R.string.quota_exceeded, Toast.LENGTH_LONG).show()
                    return@launch
                }
            }
            setConnectingUi()
            showChannelAd(AdLockActivity.MODE_CONNECT) { prepareAndConnect() }
        }
    }

    private fun disconnectFlow() {
        playTap(b.btnConnect)
        showChannelAd(AdLockActivity.MODE_DISCONNECT) { disconnectVpn() }
    }

    /**
     * Full screen channel ad: it only closes once the user has opened the channel and come back,
     * so the connection / disconnection continues right after that visit.
     */
    private fun showChannelAd(mode: String, onDone: () -> Unit) {
        lifecycleScope.launch {
            val placement = if (mode == AdLockActivity.MODE_DISCONNECT) "disconnect_full" else "connect_full"
            val ad = withContext(Dispatchers.IO) { ApiClient.fetchAd(placement) }.getOrNull()
                ?: withContext(Dispatchers.IO) { ApiClient.fetchAd("connect") }.getOrNull()
            val url = ad?.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
            if (ad == null && url.isNullOrBlank()) {
                onDone()
                return@launch
            }
            pendingAction = if (mode == AdLockActivity.MODE_DISCONNECT) ACTION_NONE else ACTION_CONNECT
            adGateLauncher.launch(Intent(this@MainActivity, AdLockActivity::class.java).apply {
                putExtra(AdLockActivity.EXTRA_MODE, mode)
                putExtra(AdLockActivity.EXTRA_TITLE, ad?.title ?: "")
                putExtra(AdLockActivity.EXTRA_BODY, ad?.body ?: getString(R.string.adlock_hint))
                putExtra(AdLockActivity.EXTRA_IMAGE, ad?.image_url ?: "")
                putExtra(AdLockActivity.EXTRA_URL, url ?: "")
                putExtra(AdLockActivity.EXTRA_AD_ID, ad?.id ?: 0)
                putExtra(AdLockActivity.EXTRA_PLACEMENT, ad?.placement ?: placement)
            })
        }
    }

    private fun prepareAndConnect() {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            pendingAction = ACTION_CONNECT
            vpnPrepareLauncher.launch(intent)
        } else startVpnService()
    }

    private fun startVpnService() {
        lastUp = 0L; lastDown = 0L; lastStatsAt = 0L
        b.tvDownloadSpeed.text = "0 B/s"
        b.tvUploadSpeed.text = "0 B/s"
        b.tvDownloadTotal.text = "${getString(R.string.total)}: 0 B"
        b.tvUploadTotal.text = "${getString(R.string.total)}: 0 B"
        val i = Intent(this, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_CONNECT
            putExtra(NovaVpnService.EXTRA_CONFIG, Prefs.selectedServerConfig)
        }
        ContextCompat.startForegroundService(this, i)
        setConnectingUi()
    }

    private fun disconnectVpn() {
        val i = Intent(this, NovaVpnService::class.java).apply { action = NovaVpnService.ACTION_DISCONNECT }
        startService(i)
        setConnectedUi(false)
        lifecycleScope.launch(Dispatchers.IO) {
            val total = (lastUp + lastDown)
            if (total > 0) ApiClient.reportUsage(total, 0)
        }
        refreshFromServer()
    }

    private fun updateSpeed(up: Long, down: Long) {
        val now = System.currentTimeMillis()
        if (lastStatsAt > 0L) {
            val dt = ((now - lastStatsAt).coerceAtLeast(1)).toDouble() / 1000.0
            val upSpeed = ((up - lastUp).coerceAtLeast(0)).toDouble() / dt
            val downSpeed = ((down - lastDown).coerceAtLeast(0)).toDouble() / dt
            b.tvUploadSpeed.text = formatBytes(upSpeed.toLong()) + "/s"
            b.tvDownloadSpeed.text = formatBytes(downSpeed.toLong()) + "/s"
        }
        lastUp = up; lastDown = down; lastStatsAt = now
        b.tvUploadTotal.text = "${getString(R.string.total)}: ${formatBytes(up)}"
        b.tvDownloadTotal.text = "${getString(R.string.total)}: ${formatBytes(down)}"
    }

    private fun setConnectingUi() {
        b.tvStatus.text = getString(R.string.connecting)
        b.tvStatusHint.text = getString(R.string.connecting)
        b.tvConnectLabel.text = getString(R.string.connecting)
        b.btnConnect.setBackgroundResource(R.drawable.bg_connect_off)
        startBreath()
    }

    private fun setConnectedUi(connected: Boolean) {
        val changed = isConnected != connected
        isConnected = connected
        stopBreath()
        if (connected) {
            b.tvStatus.text = getString(R.string.connected)
            b.tvStatusHint.text = getString(R.string.status_secure)
            b.tvConnectLabel.text = getString(R.string.disconnect)
            b.tvConnectLabel.setTextColor(ContextCompat.getColor(this, R.color.danger))
            b.btnConnect.setBackgroundResource(R.drawable.bg_connect_on)
            if (changed) playConnectEffect()
            startPulse()
            startDashRotation()
        } else {
            b.tvStatus.text = getString(R.string.disconnected)
            b.tvStatusHint.text = getString(R.string.status_not_secure)
            b.tvConnectLabel.text = getString(R.string.connect)
            b.tvConnectLabel.setTextColor(ContextCompat.getColor(this, R.color.accent))
            b.btnConnect.setBackgroundResource(R.drawable.bg_connect_off)
            if (changed) playDisconnectEffect()
            stopPulse()
            stopDashRotation()
            b.tvDownloadSpeed.text = "0 B/s"
            b.tvUploadSpeed.text = "0 B/s"
        }
    }

    // region effects

    private fun animateEntrance() {
        val blocks = listOf(b.headerBlock, b.cardConnect, b.cardStats, b.cardServer, b.cardUsage, b.adBannerContainer)
        blocks.forEachIndexed { i, view ->
            view.alpha = 0f
            view.translationY = 60f
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(80L * i)
                .setDuration(420)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }
        b.flashOverlay.alpha = 0f
    }

    private fun animateProgress(target: Int) {
        ValueAnimator.ofInt(b.progressUsage.progress, target).apply {
            duration = 700
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { b.progressUsage.progress = it.animatedValue as Int }
            start()
        }
    }

    private fun playTap(v: View) {
        v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(160).setInterpolator(AnticipateInterpolator()).start()
        }.start()
    }

    /** Expanding rings, glow flash and a shield kick when the tunnel comes up. */
    private fun playConnectEffect() {
        b.ivPower.animate().scaleX(0.4f).scaleY(0.4f).rotation(-140f).setDuration(180).withEndAction {
            b.ivPower.animate().scaleX(1f).scaleY(1f).rotation(0f).setDuration(320)
                .setInterpolator(AnticipateInterpolator()).start()
        }.start()
        shock(b.shockA, 0L)
        shock(b.shockB, 180L)
        flash(R.color.accent, 0.35f)
        b.ringOuter.animate().alpha(0.6f).setDuration(260).start()
        b.root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Red flash, ring collapse and a shake of the status text when the tunnel goes down. */
    private fun playDisconnectEffect() {
        flash(R.color.danger, 0.45f)
        b.ringOuter.animate().alpha(0.15f).setDuration(220).start()
        b.btnConnect.animate().scaleX(0.86f).scaleY(0.86f).setDuration(120).withEndAction {
            b.btnConnect.animate().scaleX(1f).scaleY(1f).setDuration(420)
                .setInterpolator(CycleInterpolator(1.5f)).start()
        }.start()
        b.tvStatus.animate().translationX(0f).setDuration(360)
            .setInterpolator(CycleInterpolator(4f)).start()
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun shock(view: View, delay: Long) {
        view.scaleX = 1f
        view.scaleY = 1f
        view.alpha = 0.9f
        view.animate().alpha(0f).scaleX(1.7f).scaleY(1.7f).setStartDelay(delay).setDuration(620)
            .setInterpolator(AccelerateInterpolator()).withEndAction {
                view.alpha = 0f
                view.scaleX = 1f
                view.scaleY = 1f
            }.start()
    }

    private fun flash(colorRes: Int, peakAlpha: Float) {
        b.flashOverlay.animate().cancel()
        b.flashOverlay.backgroundTintList =
            android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        b.flashOverlay.alpha = peakAlpha
        b.flashOverlay.animate().alpha(0f).setDuration(520)
            .setInterpolator(AccelerateInterpolator()).start()
    }

    private fun startBreath() {
        stopBreath()
        breathAnim = ObjectAnimator.ofPropertyValuesHolder(
            b.btnConnect,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f, 1f)
        ).apply {
            duration = 1100
            repeatCount = ObjectAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopBreath() {
        breathAnim?.cancel()
        breathAnim = null
        b.btnConnect.scaleX = 1f
        b.btnConnect.scaleY = 1f
    }

    private fun startPulse() {
        stopPulse()
        pulseAnim = ObjectAnimator.ofPropertyValuesHolder(
            b.ringOuter,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.22f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.22f, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.5f, 0.12f, 0.5f)
        ).apply {
            duration = 1800
            repeatCount = ObjectAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
    }

    private fun stopPulse() {
        pulseAnim?.cancel()
        pulseAnim = null
        b.ringOuter.scaleX = 1f
        b.ringOuter.scaleY = 1f
        b.ringOuter.alpha = 0.35f
    }

    private fun startDashRotation() {
        stopDashRotation()
        b.ringDash.alpha = 0.85f
        dashAnim = ObjectAnimator.ofFloat(b.ringDash, View.ROTATION, 0f, 360f).apply {
            duration = 9000
            repeatCount = ObjectAnimator.INFINITE
            interpolator = android.view.animation.LinearInterpolator()
            start()
        }
    }

    private fun stopDashRotation() {
        dashAnim?.cancel()
        dashAnim = null
        b.ringDash.alpha = 0f
        b.ringDash.rotation = 0f
    }

    // endregion

    private fun showErrorDialog(details: String) {
        if (isFinishing) return
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.error_details_title)
            .setMessage(details.ifBlank { getString(R.string.error_api) })
            .setPositiveButton(R.string.copy) { d, _ ->
                runCatching {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm.setPrimaryClip(ClipData.newPlainText("vpn_error", details))
                }
                d.dismiss()
            }
            .setNegativeButton(R.string.close_ok, null)
        if (details.contains("prohibited")) {
            builder.setNeutralButton(R.string.select_server) { _, _ ->
                serverPicker.launch(Intent(this, ServersActivity::class.java))
            }
        }
        builder.show()
    }

    override fun onDestroy() {
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        stopPulse()
        stopBreath()
        stopDashRotation()
        super.onDestroy()
    }

    private fun showApiDialog() {
        val input = android.widget.EditText(this)
        input.setText(Prefs.apiBaseUrl.ifBlank { com.mitarsom.vpn.BuildConfig.API_BASE_URL })
        input.hint = "https://your-api-domain.com"
        AlertDialog.Builder(this)
            .setTitle("API Base URL")
            .setMessage("آدرس API بات (برای تست) / Enter bot API base URL")
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                Prefs.apiBaseUrl = input.text.toString().trim()
                Toast.makeText(this, "Saved. Refreshing...", Toast.LENGTH_SHORT).show()
                refreshFromServer()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun formatBytes(bytes: Long): String {
        var v = bytes.toDouble()
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return String.format(Locale.US, "%.2f %s", v, units[i])
    }

    companion object {
        private const val ACTION_NONE = "none"
        private const val ACTION_CONNECT = "connect"
        private const val ACTION_RECONNECT = "reconnect"
    }
}
