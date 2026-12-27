package com.getisolated.canvasos

import android.content.Context
import android.hardware.ConsumerIrManager
import android.os.PowerManager
import android.util.Log

/**
 * Local addition: turns a projector off over the box's IR emitter when the TV goes to sleep, for a
 * projector that ignores HDMI-CEC standby (a BenQ behind an AV receiver). BenQ asks to confirm a
 * power-off, so the code is sent [Prefs.projectorIrPresses] times, [Prefs.projectorIrGapMs] apart.
 *
 * The code is NEC, written "address:command" in hex ([Prefs.projectorIrCode]); a 4-digit address is
 * extended NEC (low byte first). Off by default: nothing is sent until `projector_ir_off` is set.
 */
object Projector {
    private const val TAG = "canvasOSIr"
    private const val CARRIER = 38_000

    /**
     * Fire OS's IR HAL reads ConsumerIrManager patterns in units of 10 µs, not the documented
     * microseconds: Amazon's own Equipment Control sends an NEC leader as 901/452. A pattern in
     * microseconds comes out ten times too long and the LED never flashes, so divide by 10 there.
     */
    private val HAL_UNIT_US = if (android.os.Build.MANUFACTURER.equals("Amazon", ignoreCase = true)) 10 else 1

    /** The NEC frame for [code], in the HAL's time unit (on, off, on, …), or null if [code] does not parse. */
    fun pattern(code: String): IntArray? = frameUs(code)?.let { f -> IntArray(f.size) { f[it] / HAL_UNIT_US } }

    /** The NEC frame for [code], in microseconds (on, off, on, …), or null if [code] does not parse. */
    private fun frameUs(code: String): IntArray? {
        val parts = code.trim().split(':')
        if (parts.size != 2) return null
        val addr = parts[0].toIntOrNull(16)?.takeIf { it in 0..0xFFFF } ?: return null
        val cmd = parts[1].toIntOrNull(16)?.takeIf { it in 0..0xFF } ?: return null
        val bytes = if (parts[0].length > 2) intArrayOf(addr and 0xFF, addr shr 8, cmd, cmd.inv() and 0xFF)
        else intArrayOf(addr, addr.inv() and 0xFF, cmd, cmd.inv() and 0xFF)
        val out = ArrayList<Int>(68)
        out += 9000; out += 4500
        for (b in bytes) for (bit in 0 until 8) {
            out += 562
            out += if ((b shr bit) and 1 == 1) 1687 else 562
        }
        out += 562
        return out.toIntArray()
    }

    /** Sends the configured power-off on a background thread; [why] goes to the log. */
    fun powerOff(ctx: Context, why: String) {
        val app = ctx.applicationContext
        val prefs = Prefs(app)
        val code = prefs.projectorIrCode
        val presses = prefs.projectorIrPresses
        val gap = prefs.projectorIrGapMs
        val p = pattern(code) ?: run { Log.w(TAG, "$why: code \"$code\" is not address:command in hex"); return }
        val ir = app.getSystemService(ConsumerIrManager::class.java)
        if (ir == null || !ir.hasIrEmitter()) { Log.w(TAG, "$why: no IR emitter"); return }
        // The box is going to sleep: keep the CPU up until the last press has gone out.
        val lock = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "canvasOS:projectorOff")
            .apply { acquire(presses * (gap + 500L) + 2_000L) }
        Thread {
            try {
                for (n in 1..presses) {
                    if (n > 1) Thread.sleep(gap.toLong())
                    val r = runCatching { ir.transmit(CARRIER, p) }
                    Log.i(TAG, "$why: NEC $code press $n/$presses ${r.exceptionOrNull()?.let { "failed: $it" } ?: "sent"}")
                }
            } finally {
                if (lock.isHeld) lock.release()
            }
        }.start()
    }
}
