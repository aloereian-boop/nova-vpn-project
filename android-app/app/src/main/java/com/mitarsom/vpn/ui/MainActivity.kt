package com.mitarsom.vpn.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.MobileAds
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.AdItem
imporpackage com.mitarsom.vpn.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.MobileAds
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.AdItem
import com.mitarsom.vpn.databinding.ActivityMainBinding
import com.mitarsom.vpn.vpn.NovaVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var isConnected = false
    private var pulseAnim: ObjectAnimator? = null
    private var currentTopAd: AdItem? = null
    private var lastUp: Long = 0L
    private var lastDown: Long = 0L
    private var lastStatsAt: Long = 0L

    private val vpnPrepareLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService()
        } else {
            Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val serverPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            updateSelectedServerUi()
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NovaVpnService.ACTION_STATUS -> {
                    val connected = intent.getBooleanExtra(NovaVpnService.EXTRA_CONNECTED, false)
                    val reason = intent.getStringExtra(NovaVpnService.EXTRA_REASON) ?: ""
                    setConnectedUi(connected)
                    if (!connected && reason.startsWith("error")) {
                        Toast.makeText(this@MainActivity, reason, Toast.LENGTH_SHORT).show()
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
    }

    private fun setupClicks() {
        b.btnConnect.setOnClickListener {
            if (isConnected) disconnectVpn() else connectFlow()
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
        b.adBannerContainer.setOnClickListener {
            val ad = currentTopAd ?: return@setOnClickListener
            val url = ad.click_url
            if (!url.isNullOrBlank()) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                lifecycleScope.launch(Dispatchers.IO) { ApiClient.reportAdClick(ad.id, ad.placement) }
            }
        }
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
                b.progressUsage.progress = pct
            }.onFailure {
                // show subtle hint only if nothing loaded
                Toast.makeText(this@MainActivity, getString(R.string.error_api), Toast.LENGTH_SHORT).show()
            }
            loadTopAd()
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
            val ad = withContext(Dispatchers.IO) { ApiClient.fetchAd("bottom") }.getOrNull() ?: withContext(Dispatchers.IO) { ApiClient.fetchAd("top") }.getOrNull() ?: return@launch
            currentTopAd = ad
            b.adBannerContainer.visibility = View.VISIBLE
            if (ad.type == "google") {
                b.adTitle.visibility = View.GONE
                b.adBody.visibility = View.GONE
                b.adImage.visibility = View.GONE
                b.admobBannerFrame.visibility = View.VISIBLE
                try {
                    val adView = AdView(this@MainActivity)
                    adView.setAdSize(AdSize.BANNER)
                    adView.adUnitId = ad.admob_unit_id ?: "ca-app-pub-3940256099942544/6300978111"
                    b.admobBannerFrame.removeAllViews()
                    b.admobBannerFrame.addView(adView)
                    adView.loadAd(AdRequest.Builder().build())
                } catch (_: Exception) { }
            } else {
                b.admobBannerFrame.visibility = View.GONE
                b.adTitle.visibility = View.VISIBLE
                b.adTitle.text = ad.title ?: getString(R.string.sponsored)
                if (!ad.body.isNullOrBlank()) {
                    b.adBody.visibility = View.VISIBLE
                    b.adBody.text = ad.body
                } else b.adBody.visibility = View.GONE
                if (!ad.image_url.isNullOrBlank()) {
                    b.adImage.visibility = View.VISIBLE
                    b.adImage.load(ad.image_url)
                } else b.adImage.visibility = View.GONE
            }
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
                    val delay = Libv2ray.measureOutboundDelay(json, "proxy")
                    delay
                }
            }
            result.onSuccess { delay ->
                b.tvPing.text = if (delay > 0) "Ping:  ms" else "Ping: timeout"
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
            showConnectAdThen { prepareAndConnect() }
        }
    }

    private fun showConnectAdThen(onDone: () -> Unit) {
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) { ApiClient.fetchAd("connect") }.getOrNull()
            if (ad != null && ad.type == "manual" && (!ad.title.isNullOrBlank() || !ad.body.isNullOrBlank())) {
                Toast.makeText(this@MainActivity, ((ad.title ?: "") + "\n" + (ad.body ?: "")).trim(), Toast.LENGTH_LONG).show()
            }
            onDone()
        }
    }

    private fun prepareAndConnect() {
        val intent = VpnService.prepare(this)
        if (intent != null) vpnPrepareLauncher.launch(intent) else startVpnService()
    }

    private fun startVpnService() {
        lastUp = 0L; lastDown = 0L; lastStatsAt = 0L
        b.tvDownloadSpeed.text = "0 B/s"
        b.tvUploadSpeed.text = "0 B/s"
        b.tvDownloadTotal.text = "Total: 0 B"
        b.tvUploadTotal.text = "Total: 0 B"
        val i = Intent(this, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_CONNECT
            putExtra(NovaVpnService.EXTRA_CONFIG, Prefs.selectedServerConfig)
        }
        ContextCompat.startForegroundService(this, i)
        b.tvStatus.text = getString(R.string.connecting)
        b.tvStatusHint.text = getString(R.string.connecting)
    }

    private fun disconnectVpn() {
        val i = Intent(this, NovaVpnService::class.java).apply { action = NovaVpnService.ACTION_DISCONNECT }
        startService(i)
        setConnectedUi(false)
        lifecycleScope.launch(Dispatchers.IO) {
            // report session totals roughly (up+down as used)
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

    private fun setConnectedUi(connected: Boolean) {
        isConnected = connected
        if (connected) {
            b.tvStatus.text = getString(R.string.connected)
            b.tvStatusHint.text = getString(R.string.status_secure)
            b.tvConnectLabel.text = getString(R.string.disconnect)
            b.tvConnectLabel.setTextColor(ContextCompat.getColor(this, R.color.danger))
            b.btnConnect.setBackgroundResource(R.drawable.bg_connect_on)
            startPulse()
        } else {
            b.tvStatus.text = getString(R.string.disconnected)
            b.tvStatusHint.text = getString(R.string.status_not_secure)
            b.tvConnectLabel.text = getString(R.string.connect)
            b.tvConnectLabel.setTextColor(ContextCompat.getColor(this, R.color.accent))
            b.btnConnect.setBackgroundResource(R.drawable.bg_connect_off)
            stopPulse()
            b.tvDownloadSpeed.text = "0 B/s"
            b.tvUploadSpeed.text = "0 B/s"
        }
    }

    private fun startPulse() {
        stopPulse()
        pulseAnim = ObjectAnimator.ofPropertyValuesHolder(
            b.ringOuter,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.25f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.25f, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.25f, 0.05f, 0.25f)
        ).apply {
            duration = 1600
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
        b.ringOuter.alpha = 0.25f
    }

    override fun onDestroy() {
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        stopPulse()
        super.onDestroy()
    }

    private fun showApiDialog() {
        val input = android.widget.EditText(this)
        input.setText(Prefs.apiBaseUrl.ifBlank { com.mitarsom.vpn.BuildConfig.API_BASE_URL })
        input.hint = "https://your-api-domain.com"
        android.app.AlertDialog.Builder(this)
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
}



