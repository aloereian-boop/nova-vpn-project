package com.mitarsom.vpn.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import coil.load
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Links
import com.mitarsom.vpn.data.NavItem
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.ServerItem
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.data.UserProfile
import com.mitarsom.vpn.databinding.ActivityMainBinding
import com.mitarsom.vpn.vpn.NovaVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var connected = false
    private var pendingProfile: UserProfile? = null
    private var lastDownTotal = 0L
    private var lastUpTotal = 0L
    private var downSpeed = 0L
    private var upSpeed = 0L
    private var lastUpTime = 0L
    private var lastDownTotalAtTick = 0L
    private var lastUpTotalAtTick = 0L
    private var tickRunning = false

    private var breath: ObjectAnimator? = null
    private var pulse: ObjectAnimator? = null
    private var dashRotation: ObjectAnimator? = null

    private val serverPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshServerLabel() }
    private val connectPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) startVpn() else toast(R.string.vpn_denied)
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // The gate never returns an action: the tap that follows the closed ad performs the work.
    private val adGate = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    private var lastAdGateOpen = 0L
    private var lastConnectGateClose = 0L
    private var lastDisconnectGateClose = 0L
    private var errorShownFor = ""

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            if (intent.action == NovaVpnService.ACTION_STATUS) {
                val on = intent.getBooleanExtra(NovaVpnService.EXTRA_CONNECTED, false)
                val reason = intent.getStringExtra(NovaVpnService.EXTRA_REASON) ?: ""
                setConnected(on)
                if (!on && reason.startsWith("error:") && errorShownFor != reason) {
                    errorShownFor = reason
                    showError(reason.removePrefix("error:"))
                }
            } else if (intent.action == NovaVpnService.ACTION_STATS) {
                onStats(intent.getLongExtra(NovaVpnService.EXTRA_UP, 0L), intent.getLongExtra(NovaVpnService.EXTRA_DOWN, 0L))
            }
        }
    }

    private var appliedTheme = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        Theming.apply(this)
        appliedTheme = Prefs.theme
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        if (Prefs.deviceId.isBlank()) {
            Prefs.deviceId = java.util.UUID.randomUUID().toString()
        }
        if (Prefs.apiBaseUrl.isBlank()) Prefs.apiBaseUrl = com.mitarsom.vpn.BuildConfig.API_BASE_URL

        renderState()
        b.btnConnect.setOnClickListener { onConnectTapped() }
        b.cardServer.setOnClickListener { serverPicker.launch(Intent(this, ServersActivity::class.java)) }
        b.ivPower.setColorFilter(Color.WHITE)

        b.btnConnect.setOnLongClickListener {
            showApiSettings(); true
        }

        registerReceiverSafely()
        noticeUrlFromIntent()
        refreshServerLabel()
        syncProfile()
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { ApiClient.register(this@MainActivity) } }
            runCatching { withContext(Dispatchers.IO) { ApiClient.reportUsage(0, 0) } }.onSuccess { p -> lastDownTotal = p.used_bytes; lastUpTotal = 0L }
            if (Prefs.theme != appliedTheme) {
                runOnUiThread { recreate() }
                return@launch
            }
            runOnUiThread {
                renderNavs()
                refreshServerLabel()
                loadAd()
                checkNotice()
                askNotificationPermission()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        noticeUrlFromIntent()
    }

    private fun noticeUrlFromIntent() {
        val url = intent?.getStringExtra(Notices.EXTRA_URL)?.takeIf { it.isNotBlank() } ?: return
        intent?.removeExtra(Notices.EXTRA_URL)
        if (!Links.open(this, url)) toast(R.string.adlock_no_app)
    }

    override fun onResume() {
        super.onResume()
        refreshServerLabel()
        renderNavs()
        loadAd()
        syncProfile()
        checkNotice()
    }

    private fun registerReceiverSafely() {
        val filter = IntentFilter().apply {
            addAction(NovaVpnService.ACTION_STATUS)
            addAction(NovaVpnService.ACTION_STATS)
        }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(statusReceiver, filter)
            }
        } catch (_: Exception) {}
    }

    // ---------- navigation strips ----------

    private fun parseNav(raw: String): List<NavItem> = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { line ->
        val parts = line.split("|", limit = 2)
        val label = parts[0].trim()
        if (label.isEmpty()) null else NavItem(label, parts.getOrNull(1)?.trim().orEmpty())
    }.take(6).toList()

    private fun navDefaults(): Pair<List<NavItem>, List<NavItem>> {
        val top = parseNav(Prefs.navTop)
        val bottom = parseNav(Prefs.navBottom).ifEmpty {
            listOf(
                NavItem(getString(R.string.nav_home), "app:home"),
                NavItem(getString(R.string.nav_servers), "app:servers"),
                NavItem(getString(R.string.your_traffic), "app:usage"),
                NavItem(getString(R.string.nav_support), Prefs.support.takeIf { it.isNotEmpty() }?.let { "https://t.me/$it" } ?: "app:support")
            )
        }
        return top to bottom
    }

    private fun renderNavs() {
        val (top, bottom) = navDefaults()
        fillNav(b.topNav, top, compact = true)
        b.topNavScroll.visibility = if (top.isEmpty()) View.GONE else View.VISIBLE
        fillNav(b.bottomNav, bottom, compact = false)
    }

    private fun fillNav(container: LinearLayout, items: List<NavItem>, compact: Boolean) {
        container.removeAllViews()
        val accent = Theming.attr(this, R.attr.appAccent, Color.parseColor("#4DD6FF"))
        val muted = Theming.attr(this, R.attr.appTextMuted, Color.parseColor("#9FB3D1"))
        val gap = dp(if (compact) 6f else 8f)
        for (item in items) {
            val tv = TextView(this)
            tv.text = item.label
            tv.maxLines = 1
            tv.textSize = if (compact) 12f else 13f
            tv.setTextColor(if (compact) muted else accent)
            tv.setBackgroundResource(R.drawable.bg_nav_pill)
            tv.setPadding(dp(if (compact) 12f else 16f), dp(if (compact) 7f else 11f), dp(if (compact) 12f else 16f), dp(if (compact) 7f else 11f))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.marginStart = gap
            lp.marginEnd = gap
            tv.layoutParams = lp
            tv.isClickable = true
            tv.foreground = ContextCompat.getDrawable(this, R.drawable.ripple_white)
            tv.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onNavClick(item)
            }
            container.addView(tv)
        }
    }

    private fun onNavClick(item: NavItem) {
        when (val target = item.target.trim()) {
            "", "app:home", "app:main" -> b.mainScroll.smoothScrollTo(0, 0)
            "app:servers" -> serverPicker.launch(Intent(this, ServersActivity::class.java))
            "app:usage" -> showUsageDialog()
            "app:connect" -> if (!connected) onConnectTapped()
            "app:disconnect" -> if (connected) disconnect()
            "app:api", "app:settings" -> showApiSettings()
            else -> {
                if (!Links.open(this, target)) toast(R.string.adlock_no_app)
            }
        }
    }

    private fun showUsageDialog() {
        val p = pendingProfile ?: return toast(R.string.loading)
        val percent = if (p.quota_bytes > 0) (p.used_bytes * 100 / p.quota_bytes).toInt() else 0
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.your_traffic)
            .setMessage(
                "${getString(R.string.used)}: ${fmtBytes(p.used_bytes)}\n" +
                    "${getString(R.string.quota)}: ${fmtBytes(p.quota_bytes)}\n" +
                    "${getString(R.string.remaining)}: ${fmtBytes(p.remaining_bytes)}  ($percent%)"
            )
            .setPositiveButton(R.string.close_ok, null)
            .setNeutralButton(R.string.select_server) { _, _ -> serverPicker.launch(Intent(this, ServersActivity::class.java)) }
            .show()
    }

    private fun showApiSettings() {
        val input = EditText(this).apply {
            hint = Prefs.apiBaseUrl
            setText(Prefs.apiBaseUrl)
            setSingleLine()
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("API")
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val v = input.text.toString().trim().trimEnd('/')
                if (v.isNotEmpty()) {
                    Prefs.apiBaseUrl = v
                    toast(R.string.loading)
                    syncProfile()
                    loadAd()
                }
            }
            .setNegativeButton(R.string.close_ok, null)
            .show()
    }

    // ---------- ad slot ----------

    private fun loadAd() {
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) {
                runCatching { ApiClient.fetchAd("top").getOrNull() }.getOrNull()
                    ?: runCatching { ApiClient.fetchAd("bottom").getOrNull() }.getOrNull()
            } ?: return@launch
            runOnUiThread { renderAd(ad) }
        }
    }

    private fun renderAd(ad: com.mitarsom.vpn.data.AdItem) {
        b.adTopContainer.visibility = View.VISIBLE
        b.adTopContainer.setOnClickListener { openAd(ad) }
        if (ad.type.equals("google", ignoreCase = true)) {
            b.adTopTitle.visibility = View.GONE
            b.adTopBody.visibility = View.GONE
            b.adTopImage.visibility = View.GONE
            b.admobTopFrame.visibility = View.VISIBLE
            loadNativeAd(ad)
            return
        }
        b.admobTopFrame.removeAllViews()
        b.admobTopFrame.visibility = View.GONE
        b.adTopTitle.text = ad.title.orEmpty()
        b.adTopTitle.visibility = if (ad.title.isNullOrBlank()) View.GONE else View.VISIBLE
        b.adTopBody.text = ad.body.orEmpty()
        b.adTopBody.visibility = if (ad.body.isNullOrBlank()) View.GONE else View.VISIBLE
        val image = ad.image_url?.takeIf { it.isNotBlank() }
        if (image != null) {
            b.adTopImage.visibility = View.VISIBLE
            runCatching { b.adTopImage.load(image) }
        } else {
            b.adTopImage.visibility = View.GONE
        }
    }

    private fun loadNativeAd(ad: com.mitarsom.vpn.data.AdItem) {
        val unit = ad.admob_unit_id?.takeIf { it.isNotBlank() } ?: "ca-app-pub-3940256099942544/2247696110"
        runCatching {
            com.google.android.gms.ads.MobileAds.initialize(this) {}
            com.google.android.gms.ads.nativead.NativeAdLoader.Builder(this)
                .setAdUnitId(unit)
                .setNativeAdOptions(com.google.android.gms.ads.nativead.NativeAdOptions.Builder().build())
                .forNativeAd { native ->
                    runOnUiThread {
                        b.admobTopFrame.removeAllViews()
                        b.admobTopFrame.addView(buildNativeView(native))
                    }
                }
                .build()
                .loadAd(com.google.android.gms.ads.AdRequest.Builder().build())
        }
    }

    private fun buildNativeView(native: com.google.android.gms.ads.nativead.NativeAd): View {
        val view = com.google.android.gms.ads.nativead.NativeAdView(this)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val headline = TextView(this).apply {
            text = native.headline.orEmpty()
            setTextColor(Theming.attr(this@MainActivity, R.attr.appText, Color.WHITE))
            textSize = 14f
            maxLines = 1
        }
        val body = TextView(this).apply {
            text = native.body.orEmpty()
            setTextColor(Theming.attr(this@MainActivity, R.attr.appTextMuted, Color.LTGRAY))
            textSize = 12f
            maxLines = 2
        }
        column.addView(headline)
        column.addView(body)
        view.addView(column, LinearLayout.LayoutParams(-1, -2))
        view.headlineView = headline
        view.bodyView = body
        return view
    }

    private fun openAd(ad: com.mitarsom.vpn.data.AdItem) {
        runCatching { lifecycleScope.launch(Dispatchers.IO) { ApiClient.reportAdClick(ad.id, ad.placement) } }
        val url = ad.click_url?.takeIf { it.isNotBlank() } ?: Prefs.channelUrl
        if (url.isNotBlank()) {
            if (!Links.open(this, url)) toast(R.string.adlock_no_app)
        }
    }

    // ---------- connection ----------

    private fun onConnectTapped() {
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (connected) {
            gateAndRun("disconnect_full", lastDisconnectGateClose) { lastDisconnectGateClose = System.currentTimeMillis(); disconnect() }
        } else {
            val link = Prefs.selectedServerConfig
            if (link.isBlank()) {
                Toast.makeText(this, R.string.no_server, Toast.LENGTH_SHORT).show()
                serverPicker.launch(Intent(this, ServersActivity::class.java))
                return
            }
            val pending = pendingProfile
            if (pending != null && pending.is_blocked == 1) {
                Toast.makeText(this, R.string.blocked, Toast.LENGTH_LONG).show()
                return
            }
            if (pending != null && pending.quota_bytes > 0 && pending.used_bytes >= pending.quota_bytes) {
                Toast.makeText(this, R.string.quota_exceeded, Toast.LENGTH_LONG).show()
                return
            }
            gateAndRun("connect_full", lastConnectGateClose) { lastConnectGateClose = System.currentTimeMillis(); ensureVpnPermission() }
        }
    }

    /** The channel ad may open once; a second tap right after it closes starts the real action. */
    private fun gateAndRun(placement: String, sinceClose: Long, action: Runnable) {
        val gateOpen = System.currentTimeMillis() - lastAdGateOpen < 2500
        if (sinceClose == 0L || gateOpen) {
            lastAdGateOpen = System.currentTimeMillis()
            adGate.launch(Intent(this, AdLockActivity::class.java).putExtra(AdLockActivity.EXTRA_PLACEMENT, placement))
        } else {
            action.run()
        }
    }

    private fun ensureVpnPermission() {
        val prepare = runCatching { VpnService.prepare(this) }.getOrNull()
        if (prepare == null) startVpn() else connectPermission.launch(prepare)
    }

    private fun startVpn() {
        val link = Prefs.selectedServerConfig
        if (link.isBlank()) {
            Toast.makeText(this, R.string.no_server, Toast.LENGTH_SHORT).show()
            return
        }
        setStatusText(R.string.connecting, R.string.tap_to_connect)
        startService(Intent(this, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_CONNECT
            putExtra(NovaVpnService.EXTRA_CONFIG, link)
        })
    }

    private fun disconnect() {
        startService(Intent(this, NovaVpnService::class.java).apply { action = NovaVpnService.ACTION_DISCONNECT })
        setConnected(false)
    }

    private fun setConnected(on: Boolean) {
        if (connected == on) { renderState(); return }
        connected = on
        renderState()
        if (on) {
            errorShownFor = ""
            playConnectEffect()
            pingSelectedServer()
        } else {
            playDisconnectEffect()
        }
    }

    @SuppressLint("SetTextI18n")
    private fun renderState() {
        b.tvStatus.text = getString(if (connected) R.string.connected else R.string.disconnected)
        b.tvStatus.setTextColor(Theming.attr(this, if (connected) R.attr.appSuccess else R.attr.appText, Color.WHITE))
        b.tvStatusHint.text = getString(if (connected) R.string.status_secure else R.string.status_not_secure)
        b.tvConnectLabel.text = getString(if (connected) R.string.disconnect else R.string.connect)
        b.btnConnect.setBackgroundResource(if (connected) R.drawable.bg_connect_on else R.drawable.bg_connect_off)
        b.ringDash.alpha = if (connected) 0.95f else 0f
        b.ivPower.setImageResource(if (connected) R.drawable.ic_shield else R.drawable.ic_globe)
        breath?.cancel()
        pulse?.cancel()
        dashRotation?.cancel()
        if (connected) {
            breath = breathe(b.btnConnect, "scaleX")
            breathe(b.btnConnect, "scaleY")
            pulse = ObjectAnimator.ofFloat(b.ringOuter, "alpha", 0.3f, 0.85f).apply {
                duration = 1400
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
            dashRotation = ObjectAnimator.ofFloat(b.ringDash, "rotation", 0f, 360f).apply {
                duration = 18000
                interpolator = LinearInterpolator()
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        } else {
            b.ringOuter.alpha = 0.35f
            b.btnConnect.scaleX = 1f
            b.btnConnect.scaleY = 1f
        }
    }

    private fun breathe(target: View, property: String): ObjectAnimator =
        ObjectAnimator.ofFloat(target, property, 1f, 1.035f).apply {
            duration = 1800
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

    private fun setStatusText(statusRes: Int, hintRes: Int) {
        b.tvStatus.setText(statusRes)
        b.tvStatusHint.setText(hintRes)
    }

    private fun playConnectEffect() {
        flash(0.85f)
        shock(b.shockA, 0L)
        shock(b.shockB, 220L)
        b.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun playDisconnectEffect() {
        flash(0.45f)
        b.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    private fun shock(view: View, delay: Long) {
        view.alpha = 1f
        view.scaleX = 0.6f
        view.scaleY = 0.6f
        view.postDelayed({
            view.animate().scaleX(1.9f).scaleY(1.9f).alpha(0f).setDuration(950)
                .setInterpolator(AccelerateDecelerateInterpolator()).start()
        }, delay)
    }

    private fun flash(maxAlpha: Float) {
        b.flashOverlay.animate().cancel()
        b.flashOverlay.alpha = 0f
        b.flashOverlay.animate().alpha(maxAlpha).setDuration(140).withEndAction {
            b.flashOverlay.animate().alpha(0f).setDuration(520).start()
        }.start()
    }

    private fun onStats(up: Long, down: Long) {
        if (down > lastDownTotal) downSpeed = down - lastDownTotal
        if (up > lastUpTotal) upSpeed = up - lastUpTotal
        lastDownTotal = down
        lastUpTotal = up
        renderSpeeds()
    }

    private fun renderSpeeds() {
        b.tvDownloadSpeed.text = "↓ " + fmtBytes(downSpeed) + "/s"
        b.tvUploadSpeed.text = "↑ " + fmtBytes(upSpeed) + "/s"
        b.tvTrafficTotal.text = "${getString(R.string.total)}: ↓ ${fmtBytes(lastDownTotal)}  ·  ↑ ${fmtBytes(lastUpTotal)}"
        if (connected && !tickRunning) {
            tickRunning = true
            lastUpTime = System.currentTimeMillis()
            lastDownTotalAtTick = lastDownTotal
            lastUpTotalAtTick = lastUpTotal
            lifecycleScope.launch {
                while (connected && tickRunning) {
                    delayKeepAlive()
                    val now = System.currentTimeMillis()
                    if (lastDownTotal == lastDownTotalAtTick && lastUpTotal == lastUpTotalAtTick && now - lastUpTime > 2500) {
                        downSpeed = 0L
                        upSpeed = 0L
                        renderSpeeds()
                    } else {
                        lastDownTotalAtTick = lastDownTotal
                        lastUpTotalAtTick = lastUpTotal
                        lastUpTime = now
                    }
                }
                tickRunning = false
            }
        }
    }

    private suspend fun delayKeepAlive() {
        kotlinx.coroutines.delay(1200)
    }

    // ---------- misc ----------

    private fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) runCatching { notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    }

    private fun refreshServerLabel() {
        val name = Prefs.selectedServerName
        b.tvSelectedServer.text = if (name.isBlank()) getString(R.string.no_server) else name
    }

    private fun syncProfile() {
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { ApiClient.fetchProfile() } }
                .onSuccess { r -> r.onSuccess { pendingProfile = it } }
        }
    }

    private fun checkNotice() {
        lifecycleScope.launch {
            val notice = withContext(Dispatchers.IO) { runCatching { ApiClient.fetchNotice().getOrNull() }.getOrNull() } ?: return@launch
            if (notice.id <= Prefs.seenBroadcastId) return@launch
            Prefs.seenBroadcastId = notice.id
            withContext(Dispatchers.IO) { ApiClient.ackNotice() }
            Notices.show(this@MainActivity, notice)
        }
    }

    private fun pingSelectedServer() {
        val cfg = Prefs.selectedServerConfig
        if (cfg.isBlank()) return
        lifecycleScope.launch {
            val ms = withContext(Dispatchers.IO) { com.mitarsom.vpn.data.Ping.measure(cfg) }
            b.tvPing.text = if (ms > 0) "Ping ${ms}ms" else "Ping --"
        }
    }

    private fun showError(details: String) {
        setStatusText(R.string.disconnected, R.string.tap_to_connect)
        val short = details.take(220)
        val builder = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.error_details_title)
            .setMessage(short)
            .setPositiveButton(R.string.copy) { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("vpn-error", details))
            }
            .setNegativeButton(R.string.close_ok, null)
        if (details.contains("prohibited")) {
            builder.setNeutralButton(R.string.select_server) { _, _ -> serverPicker.launch(Intent(this, ServersActivity::class.java)) }
        }
        builder.show()
    }

    private fun fmtBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var i = 0
        while (value >= 1024 && i < units.size - 1) {
            value /= 1024; i++
        }
        return String.format("%.2f %s", value, units[i])
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(res: Int) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        tickRunning = false
        breath?.cancel(); pulse?.cancel(); dashRotation?.cancel()
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }
}
