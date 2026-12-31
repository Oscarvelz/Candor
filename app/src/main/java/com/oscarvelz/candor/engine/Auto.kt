package com.oscarvelz.candor.engine

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** A starting point read from the photo's own light. It sets sliders, so every choice can be seen and changed. */
object Auto {
    fun of(px: IntArray): Grade {
        val h = IntArray(256); var n = 0
        for (c in px) if (c ushr 24 > 127) { h[(Planes.luma(c) * 255 + .5f).toInt()]++; n++ }
        val g = Grade()
        if (n == 0) return g
        fun pct(q: Float): Float { var a = 0; val t = n * q; for (i in 0..255) { a += h[i]; if (a >= t) return i / 255f }; return 1f }
        fun share(a: Int, b: Int): Float { var s = 0; for (i in a..b) s += h[i]; return s / n.toFloat() }
        val lo = pct(0.005f); val mid = pct(0.5f); val hi = pct(0.995f)
        val ev = ln(Col.toLin(0.45f) / Col.toLin(max(mid, 0.03f))) / ln(2f)
        g[P.EXPOSURE] = (ev * 0.38f / 2.2f * 100f).coerceIn(-22f, 38f)
        if (hi < 0.95f) g[P.WHITES] = min(60f, (0.96f - hi) * 260f)
        if (lo > 0.04f) g[P.BLACKS] = max(-70f, -(lo - 0.02f) * 420f)
        g[P.SHADOWS] = min(45f, share(0, 45) * 90f)
        g[P.HIGHLIGHTS] = -min(50f, share(225, 255) * 120f)
        g[P.CONTRAST] = if (hi - lo < 0.7f) 14f else 6f
        g[P.VIBRANCE] = 14f; g[P.CLARITY] = 8f
        for (p in P.values()) g[p] = Math.round(g[p]).toFloat()
        return g
    }
}
