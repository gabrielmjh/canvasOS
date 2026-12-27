package com.getisolated.canvasos

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Local addition: the volume of an Onkyo (Integra, Pioneer) receiver on the local network, for
 * the Apple TV Remote bridge's volume buttons ([AppleRemote], [Prefs.receiverVolume]). The TV's
 * sound goes through the receiver, which Android's own volume keys do not reach; the receiver
 * takes "volume up", "volume down" and "mute" over its network control port (eISCP, 60128).
 * It is found by its own discovery broadcast and remembered ([Prefs.receiverHost]); nothing is
 * sent anywhere but to that receiver. Called on the remote's key thread: blocking, briefly.
 */
object Receiver {
    private const val TAG = "canvasOSReceiver"
    private const val PORT = 60128
    private var sock: Socket? = null
    private var retryAt = 0L

    /** An eISCP packet: "ISCP", the header's size, the message's size, version 1, then "!1<command>\r". */
    fun packet(command: String, unit: Char = '1'): ByteArray {
        val data = "!$unit$command\r".toByteArray()
        val head = ByteArray(16)
        "ISCP".toByteArray().copyInto(head)
        head[7] = 16
        head[8] = (data.size ushr 24).toByte(); head[9] = (data.size ushr 16).toByte(); head[10] = (data.size ushr 8).toByte(); head[11] = data.size.toByte()
        head[12] = 1
        return head + data
    }

    /** Sends the volume [key] to the receiver. False when it is off in settings, not a volume key, or the receiver cannot be reached: the key then goes the usual way. */
    @Synchronized
    fun volume(ctx: Context, key: Int): Boolean {
        val prefs = Prefs(ctx)
        if (!prefs.receiverVolume) return false
        val command = when (key) {
            KeyEvent.KEYCODE_VOLUME_UP -> "MVLUP"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "MVLDOWN"
            KeyEvent.KEYCODE_VOLUME_MUTE -> "AMTTG"
            else -> return false
        }
        for (attempt in 0..1) {
            val s = sock ?: connect(prefs) ?: return false
            try {
                s.getOutputStream().apply { write(packet(command)); flush() }
                return true
            } catch (e: IOException) {
                close() // gone quiet since the last press: once more on a new connection
            }
        }
        return false
    }

    private fun connect(prefs: Prefs): Socket? {
        val now = SystemClock.elapsedRealtime()
        if (now < retryAt) return null
        val known = prefs.receiverHost
        val host = known.ifEmpty { discover().orEmpty() }
        if (host.isEmpty()) { retryAt = now + 30_000; return null }
        return try {
            val s = Socket()
            s.connect(InetSocketAddress(host, PORT), 1500)
            s.tcpNoDelay = true
            // The receiver reports every change; what it says is read and dropped so its side never fills up.
            Thread({ runCatching { val b = ByteArray(512); val i = s.getInputStream(); while (i.read(b) >= 0) { } }; if (sock === s) close() }, "receiver-drain").apply { isDaemon = true }.start()
            if (known.isEmpty()) { prefs.receiverHost = host; Log.i(TAG, "receiver found at $host") }
            sock = s
            s
        } catch (e: IOException) {
            // Its address may have changed: looked for again next time.
            if (known.isNotEmpty()) prefs.receiverHost = ""
            retryAt = now + 5_000
            Log.w(TAG, "receiver not reachable at $host")
            null
        }
    }

    @Synchronized
    private fun close() {
        runCatching { sock?.close() }
        sock = null
    }

    /** Asks the local network which receiver is there (it answers its model and port); its address, or null. */
    fun discover(): String? = try {
        DatagramSocket().use { d ->
            d.broadcast = true
            d.soTimeout = 1500
            val q = packet("ECNQSTN", 'x')
            d.send(DatagramPacket(q, q.size, InetAddress.getByName("255.255.255.255"), PORT))
            val buf = ByteArray(256)
            val answer = DatagramPacket(buf, buf.size)
            d.receive(answer)
            if (String(buf, 0, answer.length, Charsets.ISO_8859_1).contains("ECN")) answer.address.hostAddress else null
        }
    } catch (e: IOException) {
        null
    }
}
