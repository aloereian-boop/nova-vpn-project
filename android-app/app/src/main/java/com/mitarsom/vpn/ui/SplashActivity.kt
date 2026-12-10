package com.mitarsom.vpn.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import com.mitarsom.vpn.R

class SplashActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.mitarsom.vpn.data.LocaleCtx.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.mitarsom.vpn.data.Theming.apply(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_splash)
        com.mitarsom.vpn.data.Theming.paintBars(this)
        Handler(Looper.getMainLooper()).postDelayed({
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }, 2400)
    }
}
