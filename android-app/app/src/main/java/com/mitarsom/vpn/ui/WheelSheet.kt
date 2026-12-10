package com.mitarsom.vpn.ui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.View
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.databinding.SheetWheelBinding
import java.util.Locale

/**
 * 1.3.8 UI - "گردونه حجم": a full-bleed flat bottom sheet hosting the [WheelSheet drawing disc][WheelView].
 *
 * Contract (fixed server-side): GET /api/v1/wheel describes the wheel, POST /api/v1/wheel/spin
 * hands out the prize. The server always decides the winning slot; the disc only *shows* it, and
 * [WheelView.spinUntil] guarantees the animation stops with that exact slice under the pointer.
 *
 * Robustness rules followed here: every network hop runs on a raw background [Thread] (house
 * style), every UI touch is wrapped in runCatching plus isFinishing/isDestroyed guards, and the
 * host callback fires exactly once when the sheet goes away.
 */
object WheelSheet {

    /**
     * Shows the wheel. [onDone] is called once, on dismiss, with the prize that was won (or null
     * if the user left without spinning) so the host can re-pull its profile.
     */
    fun show(activity: Activity, onDone: (Prize?) -> Unit) {
        runCatching {
            if (activity.isFinishing || activity.isDestroyed) return
            val b = SheetWheelBinding.inflate(activity.layoutInflater)
            val sheet = BottomSheetDialog(activity)
            Flow(activity, b, sheet, onDone).start()
        }
    }

    // ------------------------------------------------------------------ flow --

    private class Flow(
        private val activity: Activity,
        private val b: SheetWheelBinding,
        private val sheet: BottomSheetDialog,
        private val onDone: (Prize?) -> Unit
    ) {

        private var state: WheelState? = null
        private var busy = false      // a request or the spin animation owns the wheel
        private var spun = false      // one spin per sheet lifetime
        private var won: Prize? = null
        private var delivered = false

        fun start() {
            sheet.setContentView(b.root)
            // Let our own rounded, stroked layout be the sheet background - no white default panel.
            runCatching {
                sheet.window?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                    ?.let { panel ->
                        panel.setBackgroundColor(Color.TRANSPARENT)
                        val lp = panel.layoutParams
                        lp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                        panel.layoutParams = lp
                    }
            }
            runCatching { sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED }

            // server-overridable chrome text
            b.tvTitle.text = UiText.strRes("wheel_title", activity, R.string.n138_wheel_title)
            b.tvSub.text = UiText.strRes("wheel_title_sub", activity, R.string.n138_wheel_subtitle)
            b.btnClose.text = UiText.str("close", activity.getString(R.string.n138_wheel_close))

            b.btnClose.setOnClickListener { runCatching { sheet.dismiss() } }
            b.hub.setOnClickListener { onHubTapped() }
            sheet.setOnDismissListener { deliver() }

            runCatching { sheet.show() }
            loadState()
        }

        // ------------------------------------------------------------- state --

        private fun loadState() {
            if (busy) return
            busy = true
            ui { b.tvHub.text = activity.getString(R.string.n138_wheel_fetching) }
            bg138 {
                val st = UiText.wheelState(activity, Prefs.deviceId)
                ui {
                    busy = false
                    state = st
                    if (st == null) {
                        showError(activity.getString(R.string.n138_wheel_net_error))
                        b.tvHub.text = "🎁"
                        return@ui
                    }
                    render(st)
                }
            }
        }

        private fun render(st: WheelState) {
            val segs = st.segments.orEmpty()
            if (!st.enabled || segs.isEmpty()) {
                b.tvSub.text = activity.getString(R.string.n138_wheel_off)
                b.tvHub.text = "🎁"
                b.wheel.setSlices(emptyList())
                paintWheelColors()
                return
            }
            paintWheelColors()
            b.wheel.setSlices(segs.take(WheelView.MAX_SEGMENTS).map {
                WheelView.Slice(
                    UiText.str("seg_${it.i}", it.label ?: ""),
                    it.emoji ?: "🎁"
                )
            })
            val last = st.last
            if (last != null) {
                b.tvLast.visibility = View.VISIBLE
                b.tvLast.text = String.format(
                    activity.getString(R.string.n138_wheel_last),
                    "${last.emoji?.plus(" ") ?: ""}${last.label ?: ""}"
                )
            }
            if (st.available) {
                b.tvHub.text = "🎁 " + UiText.str("wheel_spin", activity.getString(R.string.n138_wheel_spin))
            } else {
                b.tvHub.text = UiText.str(
                    "wheel_wait",
                    waitText(st.nextInS, activity)
                )
            }
        }

        private fun paintWheelColors() {
            val ctx = activity
            val mid = Th138.color(ctx, R.attr.appCardMid, 0xFF13233F.toInt())
            val top = Th138.color(ctx, R.attr.appCardTop, 0xFF182C4E.toInt())
            val accent = Th138.color(ctx, R.attr.appAccent, 0xFF4DD6FF.toInt())
            val stroke = Th138.color(ctx, R.attr.appStroke, 0xFF3D5A8A.toInt())
            val text = Th138.color(ctx, R.attr.appText, 0xFFF4F8FF.toInt())
            val ring = Th138.color(ctx, R.attr.appRingStroke, 0x664DD6FF)
            b.wheel.setPalette(
                fillA = Th138.blend(mid, accent, 0.16f),
                fillB = Th138.blend(top, accent, 0.04f),
                divider = stroke,
                rim = stroke,
                labelText = text,
                pointer = accent,
                hubRing = ring
            )
        }

        // -------------------------------------------------------------- spin --

        private fun onHubTapped() {
            if (busy || spun) return
            val st = state ?: return
            if (!st.enabled) return
            if (!st.available) {
                // still in cooldown: no request, just restate the wait in Persian digits
                b.tvError.visibility = View.GONE
                b.tvHub.text = waitText(st.nextInS, activity)
                return
            }
            busy = true
            b.tvError.visibility = View.GONE
            b.tvHub.text = activity.getString(R.string.n138_wheel_spinning)
            bg138 {
                val res = UiText.spin(activity, Prefs.deviceId)
                ui {
                    val prize = res.prize
                    if (prize != null) {
                        // The server decided the slot; start the animation only now.
                        b.wheel.spinUntil(prize.slot) {
                            ui { reveal(prize) }
                        }
                    } else if (res.error == "cooldown") {
                        busy = false
                        b.tvHub.text = waitText(res.nextInS, activity)
                        showError(waitText(res.nextInS, activity))
                        // the local view is stale - heal it from the server
                        st.nextInS = res.nextInS
                        st.available = false
                    } else {
                        busy = false
                        showError(activity.getString(R.string.n138_wheel_net_error))
                        b.tvHub.text = "🎁 " + activity.getString(R.string.n138_wheel_spin)
                    }
                }
            }
        }

        private fun reveal(p: Prize) {
            busy = false
            spun = true
            won = p
            b.tvPrizeEmoji.text = if (p.emoji.isNullOrEmpty()) "🎁" else p.emoji
            b.tvPrizeLabel.text = if (p.label.isNullOrEmpty()) "🎁" else p.label
            b.tvPrizeNote.text = noteFor(p, activity)
            b.stripPrize.visibility = View.VISIBLE
            b.tvHub.text = "🎁"
            b.tvSub.text = activity.getString(R.string.n138_wheel_retry)
        }

        private fun noteFor(p: Prize, ctx: Context): String = when (p.kind) {
            "gb" -> ctx.getString(R.string.n138_kind_gb)
            "days" -> ctx.getString(R.string.n138_kind_days)
            "endpoint" -> when (p.endpoint) {
                "created" -> ctx.getString(R.string.n138_kind_created)
                "exists" -> ctx.getString(R.string.n138_kind_exists)
                else -> ctx.getString(R.string.n138_kind_none)
            }
            else -> ctx.getString(R.string.n138_kind_none)
        }

        // ------------------------------------------------------------ misc --

        private fun deliver() {
            if (delivered) return
            delivered = true
            runCatching { onDone(won) }
        }

        private fun showError(msg: String) {
            b.tvError.text = msg
            b.tvError.visibility = View.VISIBLE
        }

        /** "⏳ X ساعت/دقیقه/ثانیه تا چرخش بعدی" with Persian digits, no ICU. */
        private fun waitText(nextInS: Int, ctx: Context): String {
            val sec = if (nextInS < 0) 0 else nextInS
            val h = sec / 3600
            val m = (sec % 3600) / 60
            return when {
                h >= 1 -> String.format(ctx.getString(R.string.n138_hub_hours), FaNum.num(h))
                m >= 1 -> String.format(ctx.getString(R.string.n138_hub_minutes), FaNum.num(m))
                else -> String.format(ctx.getString(R.string.n138_hub_seconds), FaNum.num(sec.coerceAtLeast(1)))
            }
        }

        /** Run on the UI thread only while both the activity and the sheet are still alive. */
        private inline fun ui(crossinline block: () -> Unit) {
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
    }
}

/** Raw worker threads, the way NovaVpnService does it; nothing throws out of here. */
internal fun bg138(block: () -> Unit) {
    Thread { runCatching { block() } }.start()
}

/** Resolve `?attr/...` palette colours from Kotlin; every caller passes a safe fallback. */
internal object Th138 {
    fun color(ctx: Context, attr: Int, fallback: Int): Int = runCatching {
        val tv = TypedValue()
        if (ctx.theme.resolveAttribute(attr, tv, true) && tv.type != TypedValue.TYPE_NULL) {
            tv.data
        } else {
            fallback
        }
    }.getOrDefault(fallback)

    /** Straight alpha-weighted mix; f = 0 keeps [a], f = 1 keeps [b]. */
    fun blend(a: Int, b: Int, f: Float): Int {
        val g = f.coerceIn(0f, 1f)
        val h = 1f - g
        return Color.argb(
            (Color.alpha(a) * h + Color.alpha(b) * g).toInt().coerceIn(0, 255),
            (Color.red(a) * h + Color.red(b) * g).toInt().coerceIn(0, 255),
            (Color.green(a) * h + Color.green(b) * g).toInt().coerceIn(0, 255),
            (Color.blue(a) * h + Color.blue(b) * g).toInt().coerceIn(0, 255)
        )
    }
}

/** Latin -> Persian digits, with the Persian decimal point. Deliberately ICU/Normalizer-free. */
internal object FaNum {
    fun num(v: Int): String = digits(v.toString())
    fun num(v: Double): String = digits(String.format(Locale.US, "%,.1f", v).replace(',', '٬'))
    fun digits(s: String): String = buildString(s.length) {
        for (c in s) {
            if (c in '0'..'9') append('۰' + (c - '0'))
            else append(c)
        }
    }
}
