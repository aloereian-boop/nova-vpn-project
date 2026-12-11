package com.mitarsom.vpn.ui

import android.content.Context
import com.airbnb.lottie.LottieAnimationView
import com.mitarsom.vpn.data.CrashReporter
import java.io.File
import java.io.FileInputStream

/**
 * One place to hand a Lottie view either a bundled asset name or an absolute cached-file path.
 * Asset names are canonicalised, downloaded files are opened as streams, and decode failures fall
 * back to the default sticker instead of leaving a blank view or killing the screen.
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
        view.cancelAnimation()
        view.setFailureListener { error ->
            CrashReporter.note(ctx, "sticker $target", error)
            if (target != FALLBACK) view.post { set(view, FALLBACK) }
        }
        runCatching {
            if (target.startsWith("/")) {
                val source = File(target)
                val cacheKey = "${source.absolutePath}:${source.lastModified()}:${source.length()}"
                view.setAnimation(FileInputStream(source), cacheKey)
            } else {
                view.setAnimation(target)
            }
        }.onFailure {
            CrashReporter.note(ctx, "sticker $target set failed", it)
            if (target != FALLBACK) set(view, FALLBACK)
        }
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
