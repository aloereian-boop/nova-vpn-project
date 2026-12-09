package com.mitarsom.vpn

import android.app.Application
import com.mitarsom.vpn.data.Prefs
import go.Seq
import libv2ray.Libv2ray
import java.io.File

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        try {
            Seq.setContext(applicationContext)
            val baseDir = File(filesDir, "xray").apply { mkdirs() }
            val assetsDir = File(baseDir, "assets").apply { mkdirs() }
            val deviceId = android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "ayande"
            Libv2ray.initCoreEnv(assetsDir.absolutePath, deviceId)
        } catch (_: Exception) {}
    }
}
