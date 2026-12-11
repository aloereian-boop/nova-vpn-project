package com.mitarsom.vpn.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ApiClient
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.ServerItem
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.databinding.ActivityServersBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServersActivity : AppCompatActivity() {

    private lateinit var b: ActivityServersBinding

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.mitarsom.vpn.data.LocaleCtx.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Theming.apply(this)
        super.onCreate(savedInstanceState)
        b = ActivityServersBinding.inflate(layoutInflater)
        setContentView(b.root)
        Theming.paintBars(this)

        b.btnBack.setOnClickListener { finish() }
        b.btnRefreshServers.setOnClickListener { loadServers(); loadUsage() }
        b.btnCheckStatus.setOnClickListener { checkAllStatus() }
        b.rvServers.layoutManager = LinearLayoutManager(this)
        // The usage card lives here since 1.3.8, so its heading follows the bot's wording too.
        b.tvUsageTitle.text = UiText.strRes("quota_title", this, R.string.your_traffic)
        Stickers.set(b.stickerVault, UiText.lottieAsset(this, "volume", "emoji_vault.json"))
        b.stickerVault.loop(true)
        b.stickerVault.playAnimation()
        loadServers()
        loadUsage()
    }

    private var adapter: ServerAdapter? = null
    private var checking = false

    /** Live TCP reachability for every config, measured in parallel so N rows take ~3s not 3s*N. */
    private fun checkAllStatus() {
        val a = adapter ?: return
        if (a.items.isEmpty() || checking) return
        checking = true
        a.beginPingCheck()
        b.btnCheckStatus.setText(R.string.checking)
        lifecycleScope.launch {
            val jobs = a.items.map { s ->
                async(Dispatchers.IO) { s.id to com.mitarsom.vpn.data.Ping.measure(s.config) }
            }
            jobs.forEach { job ->
                val (id, ms) = runCatching { job.await() }.getOrNull() ?: return@forEach
                if (!isFinishing) a.reportPing(id, ms)
            }
            if (!isFinishing) {
                b.btnCheckStatus.setText(R.string.check_status)
                toast(R.string.check_done)
            }
            checking = false
        }
    }

    private fun toast(res: Int) {
        android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun loadServers() {
        b.tvEmpty.visibility = View.VISIBLE
        b.stickerEmpty.visibility = View.GONE
        b.tvEmpty.text = getString(R.string.loading)
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { ApiClient.fetchServers() }
            if (isFinishing) return@launch
            res.onSuccess { list ->
                if (list.isEmpty()) {
                    b.tvEmpty.text = getString(R.string.no_servers)
                    b.stickerEmpty.visibility = View.VISIBLE
                    adapter = ServerAdapter(emptyList()) {}
                    b.rvServers.adapter = adapter
                } else {
                    b.tvEmpty.visibility = View.GONE
                    adapter = ServerAdapter(list) { s -> onServerSelected(s) }
                    b.rvServers.adapter = adapter
                }
            }.onFailure { e ->
                b.stickerEmpty.visibility = View.VISIBLE
                b.tvEmpty.text = getString(R.string.error_api) + "\n" + (e.message ?: "")
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun loadUsage() {
        lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { runCatching { ApiClient.fetchProfile().getOrNull() }.getOrNull() }
                ?: return@launch
            if (isFinishing) return@launch
            val quota = profile.quota_bytes
            val used = profile.used_bytes
            val percent = if (quota > 0) (used * 100 / quota).toInt().coerceIn(0, 100) else 0
            b.progressUsage.progress = percent
            b.tvUsagePercent.text = "$percent%"
            b.tvUsed.text = fmtBytes(used)
            b.tvQuota.text = fmtBytes(quota)
            b.tvRemaining.text = fmtBytes(profile.remaining_bytes)
            if (profile.speed_cap_kbps > 0) {
                b.tvSpeedCap.text = getString(R.string.speed_cap_value, profile.speed_cap_kbps) +
                    if (profile.online_peers > 0) " · " + getString(R.string.online_count_value, profile.online_peers) else ""
                b.tvSpeedCap.visibility = View.VISIBLE
            } else {
                b.tvSpeedCap.visibility = View.GONE
            }
        }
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

    private fun onServerSelected(s: ServerItem) {
        Prefs.selectedServerId = s.id
        Prefs.selectedServerName = "${s.flag ?: ""} ${s.name}".trim()
        Prefs.selectedServerConfig = s.config
        Prefs.selectedServerProtocol = s.protocol
        setResult(Activity.RESULT_OK, Intent().putExtra("server_id", s.id))
        finish()
    }
}
