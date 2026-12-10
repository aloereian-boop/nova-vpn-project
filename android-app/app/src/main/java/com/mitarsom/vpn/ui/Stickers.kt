package com.mitarsom.vpn.ui

import android.content.Context
import com.airbnb.lottie.LottieAnimationView
import com.mitarsom.vpn.data.CrashReporter

/**
 * One place to hand a Lottie view an asset name.
 *
 * setAnimation() opens the asset path exactly as given: it appends no ".json" and looks in no
 * "animations" folder, so a name typed without its suffix silently loads nothing. Names are
 * canonicalised here and a file that is not in the APK falls back to the default sticker, and every
 * view gets a failure listener so a decode problem is recorded instead of killing the screen.
 */
object Stickers {

    private const val FALLBACK = "sticker.json"

    private var files: Set<String>? = null

    fun file(name: String?): String {
        val trimmed = (name ?: "").trim().trimStart('/').substringAfterLast('/')
        if (trimmed.isEmpty()) return FALLBACK
        return if (trimmed.endsWith(".json")) trimmed else "$trimmed.json"
    }

    fun set(view: LottieAnimationView, name: String?) {
        val ctx = view.context
        var target = file(name)
        if (!available(ctx).contains(target)) target = FALLBACK
        view.setFailureListener { CrashReporter.note(ctx, "sticker $target", it) }
        runCatching { view.setAnimation(target) }
            .onFailure { CrashReporter.note(ctx, "sticker $target set failed", it) }
    }

    /** Asset listing of the sticker folders, read once per process. */
    private fun available(ctx: Context): Set<String> {
        files?.let { return it }
        val found = HashSet<String>()
        for (dir in arrayOf("", "animations")) {
            runCatching { ctx.assets.list(dir)?.let { found.addAll(it) } }
        }
        // An empty listing means the asset manager gave nothing usable; load by name and hope.
        return found.also { files = it }
    }
}
