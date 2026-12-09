package com.novavpn.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.novavpn.app.R
import com.novavpn.app.data.ApiClient
import com.novavpn.app.data.Prefs
import com.novavpn.app.data.ServerItem
import com.novavpn.app.databinding.ActivityServersBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServersActivity : AppCompatActivity() {

    private lateinit var b: ActivityServersBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityServersBinding.inflate(layoutInflater)
        setContentView(b.root)

        b.btnBack.setOnClickListener { finish() }
        b.rvServers.layoutManager = LinearLayoutManager(this)
        loadServers()
    }

    private fun loadServers() {
        b.tvEmpty.visibility = View.VISIBLE
        b.tvEmpty.text = getString(R.string.loading)
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) { ApiClient.fetchServers() }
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

    private fun onServerSelected(s: ServerItem) {
        Prefs.selectedServerId = s.id
        Prefs.selectedServerName = "${s.flag ?: ""} ${s.name}".trim()
        Prefs.selectedServerConfig = s.config
        Prefs.selectedServerProtocol = s.protocol
        setResult(Activity.RESULT_OK, Intent().putExtra("server_id", s.id))
        finish()
    }
}
