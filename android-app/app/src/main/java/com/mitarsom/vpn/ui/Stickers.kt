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
        val trimmed = (name ?: "").trim()
        if (trimmed.isEmpty()) return FALLBACK
        // UiText hands out an absolute cache path for a sticker the admin uploaded; only bare asset
        // names may be normalised, a path is already the thing Lottie should open.
        if (trimmed.startsWith("/")) return if (java.io.File(trimmed).isFile) trimmed else FALLBACK
        val leaf = trimmed.trimStart('/').substringAfterLast('/')
        if (leaf.isEmpty()) return FALLBACK
        return if (leaf.endsWith(".json")) leaf else "$leaf.json"
    }

    fun set(view: LottieAnimationView, name: String?) {
        val ctx = view.context
        var target = file(name)
        if (!target.startsWith("/") && !available(ctx).contains(target)) target = FALLBACK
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
