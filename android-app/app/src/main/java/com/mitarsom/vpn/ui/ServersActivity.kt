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

        b.btnBack.setOnClickListener { finish() }
        b.btnRefreshServers.setOnClickListener { loadServers(); loadUsage() }
        b.rvServers.layoutManager = LinearLayoutManager(this)
        loadServers()
        loadUsage()
    }

    private fun loadServers() {
        b.tvEmpty.visibility = View.VISIBLE
        b.tvEmpty.text = getString(R.string.loading)
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { ApiClient.fetchServers() }
            if (isFinishing) return@launch
            res.onSuccess { list ->
                if (list.isEmpty()) {
                    b.tvEmpty.text = getString(R.string.no_servers)
                    b.rvServers.adapter = ServerAdapter(emptyList()) {}
                } else {
                    b.tvEmpty.visibility = View.GONE
                    b.rvServers.adapter = ServerAdapter(list) { s -> onServerSelected(s) }
                }
            }.onFailure { e ->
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
