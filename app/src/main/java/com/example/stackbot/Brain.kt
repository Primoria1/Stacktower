package com.example.stackbot

import android.os.Handler
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Vision + self-tuning timing for Stack-style games.
 *
 * Per frame it finds the sliding block (topmost wide band on screen) and the
 * tower's top block just below it, tracks the slider's speed with a least-squares
 * fit, predicts when the two line up, and schedules the tap early enough to
 * cover the tap latency.
 *
 * After every tap it looks at how the new block landed (how much got cut off and
 * on which side) and nudges its latency estimate, so it keeps correcting itself.
 */
class Brain(private val handler: Handler, private val doTap: () -> Unit) {
    private val S = 4                      // sample every 4th pixel
    @Volatile var latency = 0.08           // seconds from our tap to the game reacting

    private val hist = ArrayList<DoubleArray>()   // (time, slider left edge)
    private val hs = ArrayList<Int>()             // measured block heights
    private var pending = false
    private var cooldownUntil = 0.0
    private var measureAt = -1.0
    private var oldL = 0
    private var oldR = 0
    private var vTap = 0.0
    private var taps = 0
    @Volatile var status = "waiting for frames"

    private fun now() = System.nanoTime() / 1e9

    fun process(buf: ByteBuffer, stride: Int, w: Int, hgt: Int) {
        val t = now()
        val gw = w / S
        val gh = hgt / S
        val y0 = (gh * 0.12).toInt()
        val y1 = (gh * 0.85).toInt()
        val L = IntArray(gh) { -1 }
        val R = IntArray(gh) { -1 }

        fun ch(gx: Int, gy: Int, c: Int) = buf.get(gy * S * stride + gx * S * 4 + c).toInt() and 255
        fun far(gx: Int, gy: Int, r: Int, g: Int, b: Int) =
            abs(ch(gx, gy, 0) - r) + abs(ch(gx, gy, 1) - g) + abs(ch(gx, gy, 2) - b) > 60

        // 1. Left/right edge of anything that isn't background, per row.
        for (y in y0 until y1) {
            val r = ch(2, y, 0); val g = ch(2, y, 1); val b = ch(2, y, 2)
            var l = 3
            while (l < gw - 5 && !(far(l, y, r, g, b) && far(l + 1, y, r, g, b) && far(l + 2, y, r, g, b))) l++
            var rr = gw - 4
            while (rr > l && !(far(rr, y, r, g, b) && far(rr - 1, y, r, g, b) && far(rr - 2, y, r, g, b))) rr--
            if (rr - l >= gw * 0.08 && far((l + rr) / 2, y, r, g, b)) { L[y] = l; R[y] = rr }
        }

        // 2. Topmost band of 3+ valid rows = the sliding block.
        var top = -1
        var run = 0
        for (y in y0 until y1) {
            if (L[y] >= 0) { run++; if (run == 3) { top = y - 2; break } } else run = 0
        }
        if (top < 0) { hist.clear(); status = "no block found (taps=$taps)"; return }
        val m = top + 2
        val mx = L[m]

        // 3. Block height: first row below where the left edge or colour changes.
        val cx = (L[m] + R[m]) / 2
        val c0 = ch(cx, m, 0); val c1 = ch(cx, m, 1); val c2 = ch(cx, m, 2)
        val maxH = (gh * 0.12).toInt()
        var b = -1
        var y = top + 3
        while (y < minOf(top + maxH, y1)) {
            if (L[y] < 0) break
            val cd = abs(ch(cx, y, 0) - c0) + abs(ch(cx, y, 1) - c1) + abs(ch(cx, y, 2) - c2)
            if (abs(L[y] - L[m]) >= 2 || cd > 12) { b = y; break }
            y++
        }
        if (b - top >= 4) { hs.add(b - top); if (hs.size > 15) hs.removeAt(0) }
        val bh = if (hs.size >= 3) hs.sorted()[hs.size / 2] else (gh * 0.045).toInt()

        // 4. Tower top block.
        val br = top + bh + 2
        if (br >= y1 || L[br] < 0) { status = "slider at row $top, no tower below it (h=$bh)"; return }
        val bx = L[br]
        val bR = R[br]

        // 5. Learn from the last tap: how did the block land?
        if (measureAt > 0 && t >= measureAt) {
            measureAt = -1.0
            val p = when {
                bx > oldL + 1 -> (bx - oldL).toDouble()       // slider was right of tower
                bR < oldR - 1 -> -(oldR - bR).toDouble()      // slider was left of tower
                else -> 0.0
            }
            if (p != 0.0 && abs(p) < (oldR - oldL) * 0.4 && vTap != 0.0) {
                latency = (latency + 0.3 * p / vTap).coerceIn(0.0, 0.4)
            }
        }

        // 6. Track the slider (reset on bounce or when a new block spawns).
        if (hist.isNotEmpty()) {
            val last = hist.last()
            val dx = mx - last[1]
            if (abs(dx) > gw * 0.25 || t - last[0] > 0.2) {
                hist.clear()
            } else if (hist.size >= 2) {
                val prevDx = last[1] - hist[hist.size - 2][1]
                if (dx * prevDx < 0 && abs(dx) >= 1 && abs(prevDx) >= 1) hist.clear()
            }
        }
        hist.add(doubleArrayOf(t, mx.toDouble()))
        if (hist.size > 10) hist.removeAt(0)
        if (hist.size < 4 || pending || t < cooldownUntil) {
            status = "tracking slider x=$mx tower x=$bx n=${hist.size} taps=$taps"
            return
        }

        // 7. Fit speed, predict alignment time, schedule the tap.
        val n = hist.size
        val mt = hist.sumOf { it[0] } / n
        val mxm = hist.sumOf { it[1] } / n
        var num = 0.0
        var den = 0.0
        for (s in hist) {
            num += (s[0] - mt) * (s[1] - mxm)
            den += (s[0] - mt) * (s[0] - mt)
        }
        if (den < 1e-9) return
        val v = num / den
        status = "v=${v.toInt()} lat=${(latency * 1000).toInt()}ms x=$mx tower=$bx taps=$taps"
        if (abs(v) < gw * 0.2) return
        val xNow = mxm + v * (t - mt)
        val dt = (bx - xNow) / v
        if (dt <= 0) return
        val wait = dt - latency - (now() - t)
        if (wait < -0.02 || wait > 0.12) return

        pending = true
        val delay = maxOf(0.0, wait)
        val tapT = now() + delay
        handler.postDelayed({
            doTap()
            taps++
            pending = false
            oldL = bx; oldR = bR; vTap = v
            measureAt = tapT + latency + 0.45
            cooldownUntil = tapT + 0.7
            hist.clear()
        }, (delay * 1000).toLong())
    }
}
