package com.mitarsom.vpn

import android.app.Application
import com.mitarsom.vpn.data.Prefs
import go.Seq

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        // Only Seq is prepared here. initCoreEnv must run once, from the VPN service, with the
        // 32-byte device key: an early call with a raw ANDROID_ID poisons the process-wide env.
        try {
            Seq.setContext(applicationContext)
        } catch (_: Throwable) {}
        NoticeWorker.schedule(this)
    }
}
