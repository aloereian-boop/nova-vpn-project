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
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.lifecycle.lifecycleScope
import coil.load
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Links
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
    private var pinging = false

    private var dashRotation: ObjectAnimator? = null
    private var appliedSticker = ""
    private lateinit var menuActions: AppMenu.Actions

    private val serverPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshServerLabel() }
    private val connectPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) startVpn() else toast(R.string.vpn_denied)
    }
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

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

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(com.mitarsom.vpn.data.LocaleCtx.wrap(newBase))
    }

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

        Theming.paintBars(this)
        setupDrawer()
        renderState()
        applyCopy()
        b.btnConnect.setOnClickListener { onConnectTapped() }
        b.cardServer.setOnClickListener { serverPicker.launch(Intent(this, ServersActivity::class.java)) }
        // The header emoji is the menu: the app has never had a hamburger button.
        b.stickerHeader.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            openMenu()
        }
        // Ping only means something while the tunnel is up; a tap re-measures it.
        b.tvPing.setOnClickListener { if (connected) pingSelectedServer() }
        b.barTest.setOnClickListener { SpeedTestSheet.show(this) }
        b.barVolume.setOnClickListener { spinWheel() }
        b.barChannel.setOnClickListener { openTelegramUrl(Prefs.channelUrl) }
        b.barAd.setOnClickListener { watchAd() }
        b.adTopClose.setOnClickListener {
            dismissedAdId = visibleAdId
            b.adTopContainer.visibility = View.GONE
            runCatching { bannerView?.destroy() }
            bannerView = null
            b.admobTopFrame.removeAllViews()
        }

        registerReceiverSafely()
        noticeUrlFromIntent()
        refreshServerLabel()
        syncProfile()
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ApiClient.register(this@MainActivity)
                    // The private inbound the bot may have created for this device, then the copy and
                    // the emoji the admin owns. Both are cache-first, so a dead API changes nothing.
                    ApiClient.fetchEndpoint()
                    // Anything the last run left on disk goes to the bot now that there is a network.
                    com.mitarsom.vpn.data.CrashReporter.flush(applicationContext)
                }
            }
            if (Prefs.theme != appliedTheme) {
                runOnUiThread { recreate() }
                return@launch
            }
            UiText.refresh(applicationContext) { runOnUiThread { applyCopy() } }
            runOnUiThread {
                refreshServerLabel()
                applyCopy()
                loadAd()
                checkNotice()
                checkAdNotice()
                askNotificationPermission()
                welcomeGift()
            }
        }
    }

    /** The install bonus is decided by the bot from the fingerprint, so it is announced only once. */
    private fun welcomeGift() {
        // "ok" is what the bot answers the one and only time this fingerprint is granted volume.
        if (Prefs.claimReason != "ok" || Prefs.claimGb <= 0.0) return
        Prefs.claimReason = "shown"
        Toast.makeText(this, getString(R.string.welcome_gift, Prefs.claimGb.toString()), Toast.LENGTH_LONG).show()
    }

    private fun openMenu() {
        AppMenu.bind(this, b.menuPanel, menuActions) { b.drawerLayout.closeDrawer(Gravity.LEFT) }
        b.drawerLayout.openDrawer(Gravity.LEFT)
    }

    /** A standard Android drawer: slides over a dimmed scrim, answers the left-edge swipe and the
     *  back button, three quarters of the screen wide and as tall as the window. */
    private fun setupDrawer() {
        menuActions = AppMenu.Actions(
            servers = { serverPicker.launch(Intent(this, ServersActivity::class.java)) },
            themes = { ThemePicker.show(this) },
            usage = { showUsage() },
            channel = { openTelegramUrl(Prefs.channelUrl) },
            about = { showAbout() },
            wheel = { spinWheel() },
            test = { SpeedTestSheet.show(this) },
            reload = { fullReload() }
        )
        b.menuPanel.root.layoutParams = b.menuPanel.root.layoutParams.apply {
            width = (resources.displayMetrics.widthPixels * 0.75f).toInt()
        }
        b.drawerLayout.setScrimColor(0xA6000000.toInt())
        b.drawerLayout.drawerElevation = 12f * resources.displayMetrics.density
        onBackPressedDispatcher.addCallback(this) {
            if (b.drawerLayout.isDrawerOpen(Gravity.LEFT)) b.drawerLayout.closeDrawer(Gravity.LEFT)
            else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    private fun spinWheel() {
        WheelSheet.show(this) { prize ->
            if (prize != null) {
                refreshEndpoint()
                syncProfile()
            }
        }
    }

    private var reloading = false

    /**
     * The drawer's reload row: re-register, re-pull the private inbound and the profile, and make
     * UiText drop its whole cache (strings AND sticker files) before fetching /api/v1/ui again, so
     * everything on screen comes from the server, not from a five-minute-old cache.
     */
    private fun fullReload() {
        if (reloading) return
        reloading = true
        toast(R.string.reload_running)
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    ApiClient.register(this@MainActivity)
                    ApiClient.fetchEndpoint()
                    ApiClient.fetchProfile().onSuccess { pendingProfile = it }
                }
            }
            UiText.reload(applicationContext) {
                toast(R.string.reload_done)
                restartApp()
            }
        }
    }

    private fun restartApp() {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        if (launch == null) {
            recreate()
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        runCatching { startActivity(launch) }
            .onSuccess { finishAffinity() }
            .onFailure { recreate() }
    }

    /** Full-screen ad from the bottom bar: it pays volume, and the bot decides how much. */
    private fun watchAd() {
        b.barAd.isEnabled = false
        AdWall.watch(this) { reason, reward ->
            b.barAd.isEnabled = true
            if (reason == 0 && reward != null) {
                Toast.makeText(this, getString(R.string.reward_granted, "%.2f GB".format(reward.grantedGb)),
                    Toast.LENGTH_LONG).show()
                refreshEndpoint()
                syncProfile()
                if (reward.endpoint.isNotBlank()) Toast.makeText(this, R.string.endpoint_ready, Toast.LENGTH_SHORT).show()
            } else {
                toast(reason)
            }
        }
    }

    /** Pulls the device's own inbound; an empty answer means the user is still on the shared list. */
    private fun refreshEndpoint() {
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { ApiClient.fetchEndpoint() } }
                .onSuccess { if (it.isSuccess) runOnUiThread { refreshServerLabel() } }
        }
    }

    /**
     * Every fixed piece of chrome in one place, because the admin can rename any of it (and hand it
     * a different emoji) from the bot without a new APK.
     */
    private fun applyCopy() {
        b.tvAppName.text = UiText.strRes("app_name", this, R.string.app_name)
        b.tvTagline.text = UiText.strRes("tagline", this, R.string.tagline)
        b.barTestLabel.text = UiText.strRes("bar_test", this, R.string.bar_test)
        b.barVolumeLabel.text = UiText.strRes("bar_volume", this, R.string.bar_volume)
        b.barChannelLabel.text = UiText.strRes("bar_channel", this, R.string.bar_channel)
        b.barAdLabel.text = UiText.strRes("bar_ad", this, R.string.bar_ad)
        barIcon(b.barTestIcon, "test", "emoji_shield.json")
        barIcon(b.barVolumeIcon, "volume", "emoji_wheel.json")
        barIcon(b.barChannelIcon, "channel", "emoji_club.json")
        barIcon(b.barAdIcon, "ad", "emoji_coin.json")
        // The bot's «دکمه تماشای تبلیغ» switch hides the button itself, not only the reward.
        b.barAd.visibility = if (Prefs.adEnabled && Prefs.connectAdEnabled) View.VISIBLE else View.GONE
        AppMenu.bind(this, b.menuPanel, menuActions) { b.drawerLayout.closeDrawer(Gravity.LEFT) }
        Stickers.set(b.stickerHeader, UiText.headerAsset(this, Theming.headerSticker(Prefs.theme)))
        b.stickerHeader.loop(true)
        b.stickerHeader.playAnimation()
    }

    private fun barIcon(view: com.airbnb.lottie.LottieAnimationView, slot: String, fallback: String) {
        Stickers.set(view, UiText.lottieAsset(this, slot, fallback))
        view.loop(true)
        view.playAnimation()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        noticeUrlFromIntent()
    }

    private fun noticeUrlFromIntent() {
        val url = intent?.getStringExtra(Notices.EXTRA_URL)?.takeIf { it.isNotBlank() } ?: return
        val adId = intent.getIntExtra(AdNotifier.EXTRA_AD_ID, 0)
        intent?.removeExtra(Notices.EXTRA_URL)
        intent?.removeExtra(AdNotifier.EXTRA_AD_ID)
        if (adId > 0) AdNotifier.reportClick(this, adId)
        if (!Links.open(this, url)) toast(R.string.adlock_no_app)
    }

    override fun onResume() {
        super.onResume()
        UiText.refresh(applicationContext) { runOnUiThread { applyCopy() } }
        applyCopy()
        refreshServerLabel()
        loadAd()
        syncProfile()
        refreshEndpoint()
        checkNotice()
        checkAdNotice()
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

    private fun openTelegramUrl(url: String) {
        if (url.isBlank()) {
            toast(R.string.not_set)
            return
        }
        // Links.open scopes the intent to Telegram packages; the browser is only a last resort.
        if (!Links.open(this, url)) Links.openBrowser(this, url)
    }

    private fun showUsage() {
        val p = pendingProfile
        val body = if (p == null) {
            getString(R.string.loading)
        } else {
            val quota = p.quota_bytes
            val used = p.used_bytes
            val left = (quota - used).coerceAtLeast(0L)
            val pct = if (quota > 0) (used * 100 / quota).toInt().coerceIn(0, 100) else 0
            buildString {
                appendLine("🗄 ${getString(R.string.quota_total)}: ${fmtBytes(quota)}")
                appendLine("📊 ${getString(R.string.used)}: ${fmtBytes(used)}  ($pct%)")
                appendLine("💾 ${getString(R.string.remaining)}: ${fmtBytes(left)}")
                if (p.speed_cap_kbps > 0) {
                    appendLine("⚖️ ${getString(R.string.speed_cap)}: ${p.speed_cap_kbps} KB/s")
                }
                if (p.online_peers > 0) {
                    appendLine("🟢 ${getString(R.string.online_now)}: ${p.online_peers}")
                }
            }.trim()
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.menu_usage)
            .setMessage(body)
            .setPositiveButton(R.string.close_ok, null)
            .show()
        syncProfile()
    }

    private fun showAbout() {
        val crash = (com.mitarsom.vpn.data.CrashReporter.newest() ?: Prefs.lastCrash).take(1500)
        val bot = Prefs.botUsername.removePrefix("@")
        // about_text is the admin's whole «درباره ما» body from the bot; empty keeps the built-in.
        val custom = UiText.str("about_text", "").trim()
        val text = buildString {
            appendLine("${UiText.strRes("app_name", this@MainActivity, R.string.app_name)}  v${com.mitarsom.vpn.BuildConfig.VERSION_NAME}")
            if (custom.isNotEmpty()) {
                appendLine(custom)
            } else {
                appendLine(getString(R.string.about_note))
                // Support lives in the bot now, so the about sheet only has to hand out its handle.
                if (bot.isNotBlank()) appendLine(getString(R.string.about_support, "https://t.me/$bot"))
                if (Prefs.channelUrl.isNotBlank()) appendLine("📢 ${Prefs.channelUrl.removePrefix("https://")}")
            }
            // The stack of the last crash: without adb this is how a device-only fault is readable.
            if (crash.isNotBlank()) {
                appendLine()
                appendLine(getString(R.string.last_crash))
                append(crash)
            }
        }.trim()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(UiText.strRes("menu_about", this, R.string.menu_about))
            .setMessage(text)
            .setPositiveButton(R.string.close_ok, null)
            .create()
        dialog.show()
        linkifyTelegram(dialog.findViewById(android.R.id.message))
    }

    /**
     * Linkify's stock URLSpan always fires a plain ACTION_VIEW, which lands Telegram links in the
     * browser. Re-point every detected link at [Links.open] so t.me handles open inside the
     * Telegram app itself and only real web addresses fall back to the browser.
     */
    private fun linkifyTelegram(tv: android.widget.TextView?) {
        if (tv == null) return
        runCatching {
            android.text.util.Linkify.addLinks(tv, android.text.util.Linkify.WEB_URLS)
            val ss = tv.text as? android.text.Spannable ?: return@runCatching
            ss.getSpans(0, ss.length, android.text.style.URLSpan::class.java).forEach { span ->
                val start = ss.getSpanStart(span)
                val end = ss.getSpanEnd(span)
                val url = span.url ?: return@forEach
                ss.removeSpan(span)
                ss.setSpan(object : android.text.style.ClickableSpan() {
                    override fun onClick(widget: View) {
                        if (!Links.open(this@MainActivity, url)) Links.openBrowser(this@MainActivity, url)
                    }
                }, start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            tv.movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
    }

    // ---------- ad slot ----------

    private fun loadAd() {
        // The bot's switches are the point of having switches: an ad must not appear when the admin
        // turned advertising off. Resume fires often, so the banner is refetched at most every few
        // minutes -- every call is counted as an impression on the server.
        if (!Prefs.adEnabled || !Prefs.topBannerEnabled) {
            b.adTopContainer.visibility = View.GONE
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastAdFetchAt < AD_FETCH_INTERVAL_MS) return
        lastAdFetchAt = now
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) {
                runCatching { ApiClient.fetchAd("top").getOrNull() }.getOrNull()
            } ?: return@launch
            runOnUiThread { renderAd(ad) }
        }
    }

    private var lastAdFetchAt = 0L
    private var visibleAdId = 0
    private var dismissedAdId = -1

    /**
     * Notification-placement ad. Delivered on a worker thread; a phone that will not show
     * notifications (permission off, channel muted) gets the same ad as a dialog so the campaign is
     * not silently lost, and only then is it marked as seen.
     */
    private fun checkAdNotice() {
        if (!Prefs.adEnabled || !Prefs.notifAdEnabled) return
        lifecycleScope.launch {
            val ad = withContext(Dispatchers.IO) { AdNotifier.fetch(this@MainActivity) } ?: return@launch
            val posted = withContext(Dispatchers.IO) { AdNotifier.check(this@MainActivity, ad) }
            if (!posted) runCatching { AdNotifier.showInApp(this@MainActivity, ad) }
        }
    }

    private fun renderAd(ad: com.mitarsom.vpn.data.AdItem) {
        if (ad.id == dismissedAdId) return
        visibleAdId = ad.id
        b.adTopContainer.visibility = View.VISIBLE
        b.adTopContainer.setOnClickListener { openAd(ad) }
        if (ad.type.equals("google", ignoreCase = true)) {
            b.adTopTitle.visibility = View.GONE
            b.adTopBody.visibility = View.GONE
            b.adTopImage.visibility = View.GONE
            b.admobTopFrame.visibility = View.VISIBLE
            loadBanner(ad)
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

    private var bannerView: com.google.android.gms.ads.AdView? = null

    private fun loadBanner(ad: com.mitarsom.vpn.data.AdItem) {
        val unit = ad.admob_unit_id?.takeIf { it.isNotBlank() } ?: "ca-app-pub-3940256099942544/6300978111"
        b.admobTopFrame.doOnLayout { frame ->
            if (isFinishing || isDestroyed) return@doOnLayout
            val width = ((frame.width - frame.paddingLeft - frame.paddingRight) / resources.displayMetrics.density).toInt()
            if (width <= 0) return@doOnLayout
            runCatching {
                com.google.android.gms.ads.MobileAds.initialize(this) {}
                bannerView?.destroy()
                b.admobTopFrame.removeAllViews()
                val view = com.google.android.gms.ads.AdView(this)
                view.setAdSize(com.google.android.gms.ads.AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, width))
                view.adUnitId = unit
                b.admobTopFrame.addView(view)
                view.loadAd(com.google.android.gms.ads.AdRequest.Builder().build())
                bannerView = view
            }
        }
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
            disconnect()
        } else {
            val link = currentConfig()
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
            ensureVpnPermission()
        }
    }

    private fun ensureVpnPermission() {
        val prepare = runCatching { VpnService.prepare(this) }.getOrNull()
        if (prepare == null) startVpn() else connectPermission.launch(prepare)
    }

    private fun startVpn() {
        val link = currentConfig()
        if (link.isBlank()) {
            Toast.makeText(this, R.string.no_server, Toast.LENGTH_SHORT).show()
            return
        }
        b.tvStatus.setText(R.string.connecting)
        b.tvStatusHint.setText(R.string.tap_to_connect)
        startService(Intent(this, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_CONNECT
            putExtra(NovaVpnService.EXTRA_CONFIG, link)
        })
    }

    /**
     * The device's own inbound from the panel wins over the shared list: one user, one client, and no
     * neighbour watching the same tunnel. Empty means the account has no private inbound yet.
     */
    private fun currentConfig(): String = Prefs.privateLink.ifBlank { Prefs.selectedServerConfig }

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
            downSpeed = 0L
            upSpeed = 0L
            // The service flushes its last usage delta asynchronously; give it time to land.
            b.root.postDelayed({ syncProfile() }, 3000)
        }
    }

    @SuppressLint("SetTextI18n")
    private fun renderState() {
        b.tvStatus.text = if (connected) UiText.strRes("status_on", this, R.string.connected)
        else UiText.strRes("status_off", this, R.string.disconnected)
        val tint = Theming.attr(this, if (connected) R.attr.appSuccess else R.attr.appTextMuted, Color.WHITE)
        b.tvStatus.setTextColor(tint)
        // The dot is the state at a glance; the caption under the orb that only repeated the button
        // ("disconnect") is gone, so the status line is the single place this is written.
        runCatching { b.statusDot.background?.mutate()?.setTint(tint) }
        b.statusDot.alpha = if (connected) 1f else 0.5f
        b.tvStatusHint.text = if (connected) UiText.strRes("status_hint_on", this, R.string.status_secure)
        else UiText.strRes("status_hint_off", this, R.string.status_not_secure)
        // The orb carries no caption any more, so the admin's connect/disconnect wording lives on the
        // button itself: it is what an accessibility service and a long-press tooltip read out.
        b.btnConnect.contentDescription = if (connected) UiText.strRes("btn_disconnect", this, R.string.disconnect)
        else UiText.strRes("btn_connect", this, R.string.connect)
        b.btnConnect.setBackgroundResource(if (connected) R.drawable.bg_connect_on else R.drawable.bg_connect_off)
        b.ringDash.alpha = if (connected) 0.95f else 0f
        b.tvSubtitle.text = Theming.label(Prefs.theme)
        val sticker = UiText.lottieAsset(
            this, if (connected) "power_on" else "power_off",
            if (connected) "vpn_on.json" else "vpn_off.json"
        )
        if (sticker != appliedSticker) {
            appliedSticker = sticker
            Stickers.set(b.lottiePower, sticker)
        }
        b.lottiePower.loop(true)
        b.lottiePower.playAnimation()
        dashRotation?.cancel()
        if (connected) {
            b.ringOuter.alpha = 0.62f
            dashRotation = ObjectAnimator.ofFloat(b.ringDash, "rotation", 0f, 360f).apply {
                duration = 26000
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

    private fun setStatusText(statusRes: Int, hintRes: Int) {
        b.tvStatus.setText(statusRes)
        b.tvStatusHint.setText(hintRes)
    }

    private fun playConnectEffect() {
        buzz(longArrayOf(0, 34, 40, 90))
        flash(1f, Theming.attr(this, R.attr.appSuccess, 0xFF4DD6A5.toInt()))
        shockScreen(1f)
        popIn(b.btnConnect, 1.13f)
        popIn(b.ringOuter, 1.18f)
        b.cardConnect.animate().alpha(0.55f).setDuration(90).withEndAction {
            b.cardConnect.animate().alpha(1f).setDuration(420).start()
        }.start()
    }

    private fun playDisconnectEffect() {
        buzz(longArrayOf(0, 22, 34, 22))
        flash(0.8f, Theming.attr(this, R.attr.appDanger, 0xFFFF6B7A.toInt()))
        shockScreen(0.82f)
        popIn(b.btnConnect, 0.86f)
    }

    /**
     * Three rings launched from the centre of the screen and scaled past its diagonal, on the
     * overlay that sits above every card. Confined to the orb before, which is exactly what made the
     * effect look cut off.
     */
    private fun shockScreen(strength: Float) {
        val dm = resources.displayMetrics
        val diagonalPx = Math.hypot(dm.widthPixels.toDouble(), dm.heightPixels.toDouble()).toFloat()
        val ringPx = 420f * dm.density
        val reach = (diagonalPx / ringPx).coerceAtLeast(1.2f) * strength
        b.fxLayer.alpha = 1f
        b.fxLayer.visibility = View.VISIBLE
        listOf(b.shockA, b.shockB, b.shockC).forEachIndexed { i, ring ->
            shock(ring, i * 190L, reach * (1f + i * 0.14f))
        }
        // The overlay is clickable=false, but leaving it up would still eat the touch latency budget.
        b.fxLayer.postDelayed({
            runCatching {
                b.fxLayer.visibility = View.GONE
            }
        }, 1700L)
    }

    /** One-shot scale punch. Deliberately not repeating: the old infinite breathing read as jitter. */
    private fun popIn(view: View, peak: Float) {
        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
        view.animate().scaleX(peak).scaleY(peak).setDuration(130)
            .setInterpolator(AccelerateDecelerateInterpolator()).withEndAction {
                view.animate().scaleX(1f).scaleY(1f).setDuration(300)
                    .setInterpolator(AccelerateDecelerateInterpolator()).start()
            }.start()
    }

    private fun buzz(pattern: LongArray) {
        runCatching {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= 31) {
                getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator
            } ?: return
            if (!vibrator.hasVibrator()) return
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        }
    }

    private fun shock(view: View, delay: Long, peak: Float) {
        view.animate().cancel()
        view.postDelayed({
            view.alpha = 0.9f
            view.scaleX = 0.18f
            view.scaleY = 0.18f
            view.animate().scaleX(peak).scaleY(peak).alpha(0f).setDuration(1250)
                .setInterpolator(AccelerateDecelerateInterpolator()).start()
        }, delay)
    }

    private fun flash(maxAlpha: Float, tint: Int) {
        b.flashOverlay.animate().cancel()
        // mutate(): bg_flash is a shared constant state, so tinting it directly would recolour
        // every other view that uses the same drawable.
        b.flashOverlay.background?.mutate()?.let {
            it.setTint(tint)
            b.flashOverlay.background = it
        }
        b.flashOverlay.alpha = 0f
        b.flashOverlay.animate().alpha(maxAlpha).setDuration(120).withEndAction {
            b.flashOverlay.animate().alpha(0f).setDuration(760).start()
        }.start()
    }

    private fun onStats(up: Long, down: Long) {
        // One-second samples of a bursty tunnel read as pure jitter, so the label follows a light
        // average of the last few instead of snapping to every spike and drop.
        if (down > lastDownTotal) downSpeed = blend(downSpeed, down - lastDownTotal)
        if (up > lastUpTotal) upSpeed = blend(upSpeed, up - lastUpTotal)
        lastDownTotal = down
        lastUpTotal = up
        renderSpeeds()
    }

    private fun blend(prev: Long, sample: Long): Long = if (sample <= 0L) prev else (prev + sample * 3) / 4

    private fun renderSpeeds() {
        b.tvDownloadSpeed.text = "↓ " + fmtBytes(downSpeed) + "/s"
        b.tvUploadSpeed.text = "↑ " + fmtBytes(upSpeed) + "/s"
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
        val own = Prefs.privateLink.isNotBlank()
        val name = if (own) Prefs.privateLabel.ifBlank { getString(R.string.private_server) }
        else Prefs.selectedServerName
        b.tvSelectedServer.text = if (name.isBlank()) getString(R.string.no_server) else name
        // The pill says "dedicated" and nothing else: a private inbound is never shown as a link.
        b.tvServerTag.text = UiText.strRes("server_private", this, R.string.tag_private)
        b.tvServerTag.visibility = if (own) View.VISIBLE else View.GONE
    }

    private fun syncProfile() {
        lifecycleScope.launch {
            runCatching { withContext(Dispatchers.IO) { ApiClient.fetchProfile() } }
                .onSuccess { r ->
                    r.onSuccess {
                        pendingProfile = it
                        // The tunnel reads the cap at connect time, so a fresh value has to land
                        // here too and not only inside flushUsage. 0 clears it: fairness is off.
                        Prefs.speedCapKbps = it.speed_cap_kbps
                    }
                }
        }
    }

    private fun checkNotice() {
        lifecycleScope.launch {
            val notice = withContext(Dispatchers.IO) { Notices.fetchUnseen() } ?: return@launch
            // A device with notifications switched off still gets the broadcast, as a dialog.
            val delivered = withContext(Dispatchers.IO) { Notices.deliver(this@MainActivity, notice) }
            if (!delivered) Notices.showInApp(this@MainActivity, notice)
        }
    }

    private fun pingSelectedServer() {
        val cfg = currentConfig()
        if (cfg.isBlank()) return
        if (!pinging) {
            // Only a re-measure asked for by the user says so; the automatic one stays silent.
            b.tvPing.text = getString(R.string.ping_measuring)
        }
        pinging = true
        lifecycleScope.launch {
            val ms = withContext(Dispatchers.IO) { com.mitarsom.vpn.data.Ping.measure(cfg) }
            pinging = false
            val label = UiText.strRes("speed_ping", this@MainActivity, R.string.ping)
            b.tvPing.text = if (ms > 0) "$label ${ms}ms" else "$label --"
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

    private fun toast(res: Int) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        tickRunning = false
        dashRotation?.cancel()
        runCatching { b.lottiePower.cancelAnimation() }
        runCatching { bannerView?.destroy() }
        bannerView = null
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }

    companion object {
        /** Resume happens on every dialog and every return to the foreground; keep banners rare. */
        private const val AD_FETCH_INTERVAL_MS = 180_000L
    }
}
