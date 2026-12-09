package com.mitarsom.vpn

import android.app.Application
import com.mitarsom.vpn.data.Prefs

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
    }
}

