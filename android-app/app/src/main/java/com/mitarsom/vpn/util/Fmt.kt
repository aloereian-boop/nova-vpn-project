package com.mitarsom.vpn.util

object Fmt {
    private val UNITS = arrayOf("B", "KB", "MB", "GB", "TB")

    fun bytes(value: Long): String {
        if (value <= 0L) return "0 B"
        var v = value.toDouble()
        var i = 0
        while (v >= 1024 && i < UNITS.size - 1) {
            v /= 1024
            i++
        }
        return if (i == 0) "${value} ${UNITS[0]}" else String.format("%.1f %s", v, UNITS[i])
    }

    /** Per-second rate for the ongoing notification: bytes transferred in the last stats tick. */
    fun perSecond(value: Long): String = "${bytes(value)}/s"
}
