package com.mitarsom.vpn.ui

import android.app.Activity
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.mitarsom.vpn.BuildConfig
import com.mitarsom.vpn.R
import com.mitarsom.vpn.databinding.SheetSpeedtestBinding
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

/**
 * 1.3.8 UI - "تست" bottom sheet: ping / download / upload measured against the VPN host itself.
 *
 * - ping: three `HEAD /health` round trips, min + avg shown in milliseconds;
 * - download: ~6 MB streamed from `GET /api/v1/speedtest?size=`, live bar throttled to ~5 Hz;
 * - upload: ~2 MB of zeros POSTed to the same path, same live bar.
 *
 * Threading matches the house style (raw [Thread] via `bg138`). The sheet owns one
 * [AtomicBoolean] cancellation flag plus every in-flight [Call]; dismissing the sheet cancels
 * them so nothing keeps streaming, and every UI touch is guarded because the activity may die
 * mid-test. A single `@Volatile running` flag makes the test impossible to re-enter.
 */
object SpeedTestSheet {

    @Volatile
    private var running = false

    private const val DOWN_BYTES = 6L * 1024L * 1024L
    private const val UP_BYTES = 2L * 1024L * 1024L

    /** `Accept-Encoding: identity` keeps the byte counts honest - no transparent gzip inflation. */
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun show(activity: Activity) {
        runCatching {
            if (activity.isFinishing || activity.isDestroyed) return
            val b = SheetSpeedtestBinding.inflate(activity.layoutInflater)
            val sheet = BottomSheetDialog(activity)
            sheet.setContentView(b.root)
            runCatching {
                sheet.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                    ?.let { panel ->
                        panel.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        val lp = panel.layoutParams
                        lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                        panel.layoutParams = lp
                    }
                sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
            }

            b.tvTitle.text = UiText.strRes("test_title", activity, R.string.n138_test_title)
            b.tvSub.text = activity.getString(R.string.n138_speed_subtitle)

            val cancel = AtomicBoolean(false)
            val calls = CopyOnWriteArrayList<Call>()

            b.btnRun.setOnClickListener {
                if (running) {
                    b.tvStatus.text = activity.getString(R.string.n138_speed_busy)
                    return@setOnClickListener
                }
                resetUi(activity, b)
                b.btnRun.isEnabled = false
                b.tvStatus.text = activity.getString(R.string.n138_speed_running)
                running = true
                bg138 {
                    try {
                        runSteps(activity, sheet, b, cancel, calls)
                    } finally {
                        running = false
                        calls.clear()
                        ui(activity, sheet, b) {
                            b.btnRun.isEnabled = true
                            b.btnRun.text =
                                UiText.strRes("test_again", activity, R.string.n138_test_again)
                        }
                    }
                }
            }

            sheet.setOnDismissListener {
                cancel.set(true)
                runCatching { calls.forEach { it.cancel() } }
                calls.clear()
            }
            runCatching { sheet.show() }
        }
    }

    // ---------------------------------------------------------------- steps --

    private fun runSteps(
        activity: Activity,
        sheet: BottomSheetDialog,
        b: SheetSpeedtestBinding,
        cancel: AtomicBoolean,
        calls: CopyOnWriteArrayList<Call>
    ) {
        val base = BuildConfig.API_BASE_URL.trimEnd('/')
        var failed = false

        // 1) ping: 3 HEAD round trips
        ui(activity, sheet, b) { b.tvStatus.text = activity.getString(R.string.n138_speed_ping_step) }
        var min = -1
        var sum = 0L
        var hits = 0
        repeat(3) {
            if (cancel.get()) return@repeat
            val ms = runCatching {
                val call = http.newCall(Request.Builder().url("$base/health").head().build())
                calls.add(call)
                val t0 = System.nanoTime()
                call.execute().use { resp -> resp.code }
                ((System.nanoTime() - t0) / 1_000_000L).toInt()
            }.getOrNull()
            if (ms != null && ms >= 0) {
                hits++
                sum += ms
                if (min < 0 || ms < min) min = ms
            }
        }
        if (cancel.get()) return
        if (hits == 0) {
            failed = true
        } else {
            val avg = (sum / hits).toInt()
            val shown = if (min == avg) FaNum.num(min.toDouble()) else "$min/$avg".let { FaNum.digits(it) }
            ui(activity, sheet, b) {
                b.tvPingVal.text = String.format(
                    activity.getString(R.string.n138_unit_ms),
                    shown
                )
            }
        }

        // 2) download: stream ~6 MB
        if (!failed && !cancel.get()) {
            ui(activity, sheet, b) { b.tvStatus.text = activity.getString(R.string.n138_speed_down_step) }
            val down = runCatching {
                val call = http.newCall(
                    Request.Builder()
                        .url("$base/api/v1/speedtest?size=$DOWN_BYTES")
                        .header("Accept-Encoding", "identity")
                        .get().build()
                )
                calls.add(call)
                call.execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("http ${resp.code}")
                    val input = resp.body?.byteStream() ?: throw IOException("no body")
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    var lastUi = 0L
                    val t0 = System.nanoTime()
                    while (!cancel.get()) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        val now = System.nanoTime()
                        if (now - lastUi > 180_000_000L) {
                            lastUi = now
                            val frac = (total.toDouble() / DOWN_BYTES).toFloat()
                            ui(activity, sheet, b) { setBar(b.barDownTrack, b.barDownFill, frac) }
                        }
                    }
                    val secs = (System.nanoTime() - t0) / 1_000_000_000.0
                    if (cancel.get() || total <= 0L || secs <= 0.05) null
                    else total / secs / 1_000_000.0
                }
            }.getOrNull()
            if (cancel.get()) return
            if (down == null) {
                failed = true
            } else {
                ui(activity, sheet, b) {
                    setBar(b.barDownTrack, b.barDownFill, 1f)
                    b.tvDownVal.text = String.format(
                        activity.getString(R.string.n138_unit_mbps),
                        FaNum.num(down)
                    )
                }
            }
        }

        // 3) upload: POST ~2 MB of zeros
        if (!failed && !cancel.get()) {
            ui(activity, sheet, b) { b.tvStatus.text = activity.getString(R.string.n138_speed_up_step) }
            val up = runCatching {
                val body = ZeroBody(UP_BYTES, cancel) { frac ->
                    ui(activity, sheet, b) { setBar(b.barUpTrack, b.barUpFill, frac) }
                }
                val call = http.newCall(
                    Request.Builder()
                        .url("$base/api/v1/speedtest")
                        .header("Accept-Encoding", "identity")
                        .post(body)
                        .build()
                )
                calls.add(call)
                val t0 = System.nanoTime()
                call.execute().use { resp ->
                    // execute() returns once the tiny ack arrives; the window therefore covers the
                    // full 2 MB write plus the round trip, which is exactly what we want to bill.
                    val secs = (System.nanoTime() - t0) / 1_000_000_000.0
                    if (cancel.get() || !resp.isSuccessful || secs <= 0.05) null
                    else UP_BYTES / secs / 1_000_000.0
                }
            }.getOrNull()
            if (cancel.get()) return
            if (up == null) {
                failed = true
            } else {
                ui(activity, sheet, b) {
                    setBar(b.barUpTrack, b.barUpFill, 1f)
                    b.tvUpVal.text = String.format(
                        activity.getString(R.string.n138_unit_mbps),
                        FaNum.num(up)
                    )
                }
            }
        }

        ui(activity, sheet, b) {
            b.tvStatus.text = activity.getString(
                if (failed) R.string.n138_speed_failed else R.string.n138_speed_done
            )
        }
    }

    // ----------------------------------------------------------------- ui --

    private fun resetUi(activity: Activity, b: SheetSpeedtestBinding) {
        b.tvPingVal.text = activity.getString(R.string.n138_value_dash)
        b.tvDownVal.text = activity.getString(R.string.n138_value_dash)
        b.tvUpVal.text = activity.getString(R.string.n138_value_dash)
        b.btnRun.text = UiText.strRes("test_start", activity, R.string.n138_test_start)
        setBar(b.barDownTrack, b.barDownFill, 0f)
        setBar(b.barUpTrack, b.barUpFill, 0f)
    }

    /** Fill width is recomputed from the track each frame; start-anchored, so RTL grows right->left. */
    private fun setBar(track: View, fill: View, frac: Float) {
        runCatching {
            val w = track.width
            if (w <= 0) return
            val lp = fill.layoutParams
            lp.width = (w * frac.coerceIn(0f, 1f)).toInt()
            fill.layoutParams = lp
        }
    }

    /** Posts to the sheet's view tree only while the activity and the dialog are both alive. */
    private inline fun ui(
        activity: Activity,
        sheet: BottomSheetDialog,
        b: SheetSpeedtestBinding,
        crossinline block: () -> Unit
    ) {
        runCatching {
            b.root.post {
                runCatching {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (!sheet.isShowing) return@post
                    block()
                }
            }
        }
    }

    /** ~2 MB of zeros, reported back in 64 KB steps so the bar moves while OkHttp is writing. */
    private class ZeroBody(
        private val size: Long,
        private val cancel: AtomicBoolean,
        private val onProgress: (Float) -> Unit
    ) : RequestBody() {

        override fun contentType() = OCTET

        override fun contentLength(): Long = size

        override fun writeTo(sink: BufferedSink) {
            val chunk = ByteArray(64 * 1024)
            var sent = 0L
            var lastUi = 0L
            while (sent < size) {
                if (cancel.get()) throw InterruptedIOException("sheet closed")
                val n = minOf(chunk.size.toLong(), size - sent).toInt()
                sink.write(chunk, 0, n)
                sent += n
                val now = System.nanoTime()
                if (now - lastUi > 180_000_000L || sent == size) {
                    lastUi = now
                    onProgress((sent.toDouble() / size).toFloat())
                }
            }
        }

        companion object {
            private val OCTET = "application/octet-stream".toMediaType()
        }
    }
}
