package com.novavpn.app

import android.app.Application
import com.novavpn.app.data.Prefs

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
    }
}
