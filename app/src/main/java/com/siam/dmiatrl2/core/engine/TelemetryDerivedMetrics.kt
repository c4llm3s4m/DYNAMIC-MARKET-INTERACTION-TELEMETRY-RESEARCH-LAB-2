package com.siam.dmiatrl2.core.engine

/**
 * Pure-Kotlin derived telemetry metrics ported verbatim from PerpRadarScanner.
 */
object TelemetryDerivedMetrics {
    const val DEFAULT_MIN_ELAPSED_RATIO: Double = 0.15
    const val CLOSE_SETTLE_MARGIN_MS: Long = 2_000L
    private const val BASELINE_WINDOW_BARS: Int = 20

    fun boundedNetDeltaPct(buyVol: Double, sellVol: Double): Double {
        if (!buyVol.isFinite() || !sellVol.isFinite()) return 0.0
        val total = buyVol + sellVol
        if (!total.isFinite() || total <= 0.0) return 0.0
        val pct = ((buyVol - sellVol) / total) * 100.0
        return if (pct.isFinite()) pct.coerceIn(-100.0, 100.0) else 0.0
    }

    fun buySharePct(netDeltaPct: Double): Double {
        if (!netDeltaPct.isFinite()) return 50.0
        return ((100.0 + netDeltaPct.coerceIn(-100.0, 100.0)) / 2.0).coerceIn(0.0, 100.0)
    }

    fun sellSharePct(netDeltaPct: Double): Double {
        if (!netDeltaPct.isFinite()) return 50.0
        return ((100.0 - netDeltaPct.coerceIn(-100.0, 100.0)) / 2.0).coerceIn(0.0, 100.0)
    }

    fun closedDeltaPct(klines: List<EngineKline>, capturedAtMs: Long, marginMs: Long = CLOSE_SETTLE_MARGIN_MS): Double? {
        if (klines.isEmpty()) return null
        val latest = klines.lastOrNull { it.closeTimeMs <= capturedAtMs - marginMs.coerceAtLeast(0L) } ?: return null
        return boundedNetDeltaPct(latest.takerBuyBaseVolume, latest.takerSellBaseVolume)
    }

    fun barElapsedRatio(openTimeMs: Long?, closeTimeMs: Long?, capturedAtMs: Long, fallbackDurationMs: Long?): Double? {
        if (openTimeMs == null || openTimeMs < 0L) return null
        val derived = if (closeTimeMs != null && closeTimeMs >= openTimeMs) closeTimeMs - openTimeMs + 1L else null
        val dur = derived?.takeIf { it > 0L } ?: fallbackDurationMs?.takeIf { it > 0L } ?: return null
        if (capturedAtMs < openTimeMs) return null
        if (closeTimeMs != null && closeTimeMs >= openTimeMs && capturedAtMs >= closeTimeMs) return 1.0
        return ((capturedAtMs - openTimeMs).toDouble() / dur.toDouble()).coerceIn(0.0, 1.0)
    }

    fun effortPace(effortRatio: Double?, barElapsedRatio: Double?, minElapsed: Double = DEFAULT_MIN_ELAPSED_RATIO): Double? {
        if (effortRatio == null || !effortRatio.isFinite()) return null
        if (barElapsedRatio == null || !barElapsedRatio.isFinite() || barElapsedRatio < minElapsed || barElapsedRatio <= 0.0) return null
        return (effortRatio / barElapsedRatio).takeIf { it.isFinite() }
    }

    fun closedEffortRatio(klines: List<EngineKline>, capturedAtMs: Long, marginMs: Long = 0L): Double? {
        val closed = klines.filter { it.closeTimeMs <= capturedAtMs - marginMs.coerceAtLeast(0L) }
        if (closed.size < 2) return null
        val latest = closed.last()
        val preceding = closed.dropLast(1).takeLast(BASELINE_WINDOW_BARS)
        val total = latest.takerBuyBaseVolume + latest.takerSellBaseVolume
        if (!total.isFinite() || preceding.isEmpty()) return null
        val avg = preceding.sumOf { if (it.volume.isFinite()) it.volume else return null } / preceding.size
        return if (avg.isFinite() && avg > 0.0) (total / avg).takeIf { it.isFinite() } else null
    }

    fun maxClosedEffortRatio20(klines: List<EngineKline>, capturedAtMs: Long, marginMs: Long = CLOSE_SETTLE_MARGIN_MS): Double? {
        val closed = klines.filter { it.closeTimeMs <= capturedAtMs - marginMs.coerceAtLeast(0L) }
        if (closed.size < 2) return null
        val start = (closed.size - BASELINE_WINDOW_BARS).coerceAtLeast(1)
        var maxR: Double? = null
        for (idx in start until closed.size) {
            val total = closed[idx].takerBuyBaseVolume + closed[idx].takerSellBaseVolume
            if (!total.isFinite()) continue
            val bStart = (idx - BASELINE_WINDOW_BARS).coerceAtLeast(0)
            val slice = closed.subList(bStart, idx)
            if (slice.isEmpty() || slice.any { !it.volume.isFinite() }) continue
            val avg = slice.sumOf { it.volume } / slice.size
            if (avg > 0.0) {
                val r = total / avg
                if (r.isFinite()) maxR = if (maxR == null) r else maxOf(maxR, r)
            }
        }
        return maxR
    }

    fun srRangePos(klines: List<EngineKline>, windowBars: Int, capturedAtMs: Long, marginMs: Long = CLOSE_SETTLE_MARGIN_MS): Double? {
        val closed = klines.filter { it.closeTimeMs <= capturedAtMs - marginMs.coerceAtLeast(0L) }
        if (windowBars <= 0 || closed.size < windowBars) return null
        val w = closed.takeLast(windowBars)
        if (w.any { !it.low.isFinite() || !it.high.isFinite() || !it.close.isFinite() }) return null
        val minLow = w.minOf { it.low }
        val maxHigh = w.maxOf { it.high }
        return if (maxHigh > minLow) ((w.last().close - minLow) / (maxHigh - minLow)).takeIf { it.isFinite() } else null
    }

    fun srDistToLowPct(klines: List<EngineKline>, windowBars: Int, capturedAtMs: Long, marginMs: Long = CLOSE_SETTLE_MARGIN_MS): Double? {
        val closed = klines.filter { it.closeTimeMs <= capturedAtMs - marginMs.coerceAtLeast(0L) }
        if (windowBars <= 0 || closed.size < windowBars) return null
        val w = closed.takeLast(windowBars)
        if (w.any { !it.low.isFinite() || !it.close.isFinite() }) return null
        val minLow = w.minOf { it.low }
        return if (minLow > 0.0) (((w.last().close - minLow) / minLow) * 100.0).takeIf { it.isFinite() } else null
    }
}
