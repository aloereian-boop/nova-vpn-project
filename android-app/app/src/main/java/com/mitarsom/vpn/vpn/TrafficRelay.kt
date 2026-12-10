package com.mitarsom.vpn.vpn

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor

/**
 * Shapes throughput by sitting between the OS tunnel and the core.
 *
 * Xray takes the tunnel as a bare fd and does plain read/write on it, so the app can hand it one end
 * of an AF_UNIX/SOCK_SEQPACKET socketpair instead and forward packets itself. SEQPACKET keeps one
 * read() equal to one IP packet, which is exactly what the core expects (its own unit test emulates
 * a tun the same way). Anything else and the core would see a merged byte stream.
 *
 * The limit is applied as a token bucket per direction. When the downlink bucket runs dry the relay
 * simply stops draining the socketpair; the queue absorbs a second of traffic and beyond that the
 * core's non-blocking write drops segments, which TCP retransmits. That is backpressure, not a bug.
 */
class TrafficRelay(
    private val tun: ParcelFileDescriptor,
    private val relaySide: ParcelFileDescriptor,
    private val coreSide: ParcelFileDescriptor,
    private val limitBytesPerSec: () -> Long
) {
    /** The descriptor to hand the core in place of the real tunnel fd. */
    val coreFd: Int get() = coreSide.fd

    @Volatile
    private var alive = false
    private var threads: List<Thread> = emptyList()

    fun start() {
        if (alive) return
        alive = true
        // Two directions, two threads: a blocked write in one must never stall the other.
        threads = listOf(
            thread("ayande-relay-up") { pump(tun.fileDescriptor, relaySide.fileDescriptor) },
            thread("ayande-relay-down") { pump(relaySide.fileDescriptor, tun.fileDescriptor) }
        )
    }

    fun stop() {
        alive = false
        threads.forEach { runCatching { it.interrupt() } }
        threads = emptyList()
        // Closing is what actually frees the blocked Os.read calls.
        runCatching { relaySide.close() }
        runCatching { coreSide.close() }
    }

    private fun thread(name: String, body: () -> Unit) = Thread(body, name).apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY + 2
        start()
    }

    private fun pump(from: FileDescriptor, to: FileDescriptor) {
        val buffer = ByteArray(MAX_PACKET)
        var tokens = 0L
        var mark = System.nanoTime()
        while (alive) {
            val n = try {
                Os.read(from, buffer, 0, buffer.size)
            } catch (_: Throwable) {
                return
            }
            if (n == 0) return
            if (n < 0) continue
            val rate = limitBytesPerSec()
            if (rate > 0) {
                val now = System.nanoTime()
                val accrued = (now - mark) / 1_000_000L * rate / 1000L
                tokens = (tokens + accrued).coerceAtMost(rate)
                mark = now
                if (tokens < n) {
                    try {
                        Thread.sleep(((n - tokens) * 1000L / rate).coerceAtLeast(1L))
                    } catch (_: InterruptedException) {
                        return
                    }
                    mark = System.nanoTime()
                    tokens = 0L
                } else {
                    tokens -= n
                }
            }
            val written = try {
                Os.write(to, buffer, 0, n)
            } catch (_: Throwable) {
                return
            }
            // A datagram socket never writes half a packet, so anything else means the pair is gone.
            if (written != n) return
        }
    }

    companion object {
        private const val MAX_PACKET = 65536
        private const val SOCKET_BUFFER = 2 * 1024 * 1024

        /**
         * Opens the pair and hands back the relay plus the core-side fd to give to the core.
         * Buffer sizes are raised so a throttled direction queues a little instead of dropping
         * straight away.
         */
        fun open(tun: ParcelFileDescriptor, limitBytesPerSec: () -> Long): TrafficRelay? = runCatching {
            // Os.socketpair fills the two descriptors it is handed; ParcelFileDescriptor.createSocketPair
            // would be tidier but it is @hide (and hardcodes SOCK_STREAM).
            val coreFd = FileDescriptor()
            val relayFd = FileDescriptor()
            Os.socketpair(
                OsConstants.AF_UNIX,
                OsConstants.SOCK_SEQPACKET or OsConstants.SOCK_CLOEXEC,
                0,
                coreFd,
                relayFd
            )
            val coreSide = ParcelFileDescriptor.dup(coreFd)
            val relaySide = ParcelFileDescriptor.dup(relayFd)
            // dup() is the only public way in: the ParcelFileDescriptor(FileDescriptor) constructor is
            // @hide. The dups share each socket with the originals, so those are closed right away.
            runCatching { Os.close(coreFd) }
            runCatching { Os.close(relayFd) }
            runCatching {
                Os.setsockoptInt(relaySide.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_RCVBUF, SOCKET_BUFFER)
                Os.setsockoptInt(relaySide.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_SNDBUF, SOCKET_BUFFER)
            }
            TrafficRelay(tun, relaySide, coreSide, limitBytesPerSec)
        }.getOrNull()
    }
}
