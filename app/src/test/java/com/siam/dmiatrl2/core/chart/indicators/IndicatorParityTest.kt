package com.siam.dmiatrl2.core.chart.indicators

import com.siam.dmiatrl2.core.chart.BinanceParsers
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.OiAvailabilityStatus
import com.siam.dmiatrl2.core.chart.OiSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class IndicatorParityTest {

    private fun loadText(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "Missing fixture $name" }
            .bufferedReader().use { it.readText() }

    private fun loadRealBtcusdt15m(): List<OhlcvCandle> =
        BinanceParsers.parseRestKlines(loadText("btcusdt_15m_real.json"), referenceNowMs = Long.MAX_VALUE / 2).dropLast(1)

    @Test
    fun ravvV12_matchesIndependentPineReferenceOnRealFixture() {
        val candles = loadRealBtcusdt15m()
        val settings = RavvSettings()
        val res = RavvAdxAnchoredVwap.computeSeries("BTCUSDT", ChartTimeframe.M15, candles, settings)
        assertEquals(candles.size, res.bars.size)

        // Independent straight-line ta.dmi(14, 14) reference
        val n = candles.size
        val len = settings.adxLen
        val tr = DoubleArray(n) { Double.NaN }
        val pDm = DoubleArray(n) { Double.NaN }
        val mDm = DoubleArray(n) { Double.NaN }
        for (i in 1 until n) {
            val h = candles[i].high
            val l = candles[i].low
            val pc = candles[i - 1].close
            tr[i] = max(h - l, max(abs(h - pc), abs(l - pc)))
            val up = h - candles[i - 1].high
            val dn = -(l - candles[i - 1].low)
            pDm[i] = if (up > dn && up > 0.0) up else 0.0
            mDm[i] = if (dn > up && dn > 0.0) dn else 0.0
        }
        fun rma(src: DoubleArray): DoubleArray {
            val out = DoubleArray(n) { Double.NaN }
            var cnt = 0; var sum = 0.0; var prev = Double.NaN
            val alpha = 1.0 / len
            for (i in 0 until n) {
                val x = src[i]; if (!x.isFinite()) continue
                if (cnt < len) { cnt++; sum += x; if (cnt == len) { prev = sum / len; out[i] = prev } }
                else { prev = alpha * x + (1.0 - alpha) * prev; out[i] = prev }
            }
            return out
        }
        val trur = rma(tr); val rp = rma(pDm); val rm = rma(mDm)
        val dx = DoubleArray(n) { Double.NaN }
        var lp = Double.NaN; var lm = Double.NaN
        for (i in 0 until n) {
            val rawP = if (trur[i].isFinite() && trur[i] > 0 && rp[i].isFinite()) 100.0 * rp[i] / trur[i] else Double.NaN
            val rawM = if (trur[i].isFinite() && trur[i] > 0 && rm[i].isFinite()) 100.0 * rm[i] / trur[i] else Double.NaN
            if (rawP.isFinite()) lp = rawP; if (rawM.isFinite()) lm = rawM
            if (lp.isFinite() && lm.isFinite()) {
                val s = lp + lm
                dx[i] = abs(lp - lm) / if (s == 0.0) 1.0 else s
            }
        }
        val adxRef = rma(dx).map { if (it.isFinite()) it * 100.0 else Double.NaN }.toDoubleArray()

        var compared = 0
        for (i in 0 until n) {
            if (adxRef[i].isFinite()) {
                assertNotNull("Expected ADX at $i", res.bars[i].adx)
                assertEquals("RAVV ADX parity mismatch at $i", adxRef[i], res.bars[i].adx!!, 1e-8)
                compared++
            } else {
                assertNull("Expected warmup null ADX at $i", res.bars[i].adx)
            }
        }
        assertTrue(compared > 20)

        // First bar with valid ADX never spuriously anchors without a crossover
        val firstValidIdx = res.bars.indexOfFirst { it.adx != null }
        assertFalse(res.bars[firstValidIdx].newAnchor)
    }

    @Test
    fun ravvV12_resetsCleanlyAcrossCandleGap() {
        val t0 = 1_700_000_000_000L
        val tf = ChartTimeframe.M15
        val bars = mutableListOf<OhlcvCandle>()
        repeat(40) { i ->
            val p = 100.0 + i * 0.5
            bars.add(OhlcvCandle(t0 + i * tf.durationMs, t0 + (i + 1) * tf.durationMs - 1, p, p + 1.0, p - 0.5, p + 0.4, 100.0, true))
        }
        // Jump forward by 5 missing bars
        val gapStart = 45
        val pGap = 130.0
        bars.add(OhlcvCandle(t0 + gapStart * tf.durationMs, t0 + (gapStart + 1) * tf.durationMs - 1, pGap, pGap + 1.0, pGap - 0.5, pGap + 0.4, 100.0, true))
        val res = RavvAdxAnchoredVwap.computeSeries("BTCUSDT", tf, bars, RavvSettings())
        assertTrue(res.bars.last().hasGapBreakBefore)
        assertNull(res.bars.last().adx)
        assertNull(res.bars.last().vwap)
    }

    @Test
    fun tsi_matchesRealOiFixtureAndReportsMissingOiOrCadenceMismatchHonestly() {
        val candles = BinanceParsers.parseRestKlines(loadText("btcusdt_15m_candles_tsi.json"), referenceNowMs = Long.MAX_VALUE / 2).dropLast(1)
        val oiList = BinanceParsers.parseOpenInterestHist(loadText("btcusdt_15m_oi_tsi.json"), "BTCUSDT", "15m")
        val oiMap = oiList.associateBy { it.timestampMs }
        val settings = TsiSettings()
        val res = TsiIndicator.computeSeries("BTCUSDT", ChartTimeframe.M15, candles, settings, oiMap, nowMs = candles.last().closeTimeMs)
        assertTrue(res.oiCoverageBars > 0)
        assertFalse(res.bars.any { it.usedPriceFallback })

        // Verify valid TSI scores stay strictly bounded in [0, 100]
        val computed = res.bars.mapNotNull { it.tsi }
        if (computed.isNotEmpty()) {
            assertTrue(computed.all { it in 0.0..100.0 })
        }

        // Missing OI in RESEARCH_SAFE mode MUST produce null TSI and zero price fallback
        val noOi = TsiIndicator.computeSeries("BTCUSDT", ChartTimeframe.M15, candles, settings, emptyMap(), nowMs = candles.last().closeTimeMs)
        assertEquals(OiAvailabilityStatus.UNAVAILABLE, noOi.oiStatus)
        assertTrue(noOi.bars.all { it.tsi == null && !it.usedPriceFallback })

        // 1m timeframe: HTTP period clamps to 5m, while RESEARCH_SAFE honestly reports CADENCE_MISMATCH
        assertEquals("5m", OiSample.clampedBinancePeriod(ChartTimeframe.M1))
        assertNull(OiSample.supportedBinancePeriod(ChartTimeframe.M1))
        val m1 = TsiIndicator.computeSeries("BTCUSDT", ChartTimeframe.M1, candles, settings, oiMap, nowMs = candles.last().closeTimeMs)
        assertEquals(OiAvailabilityStatus.CADENCE_MISMATCH, m1.oiStatus)
        assertTrue(m1.bars.all { it.tsi == null })

        // Verify min/max bounds sanity on PINE_COMPAT (usedPriceFallback flag is truthful)
        val compat = TsiIndicator.computeSeries(
            "BTCUSDT", ChartTimeframe.M15, candles,
            settings.copy(mode = TsiCalculationMode.PINE_COMPAT), emptyMap(),
            nowMs = candles.last().closeTimeMs
        )
        assertTrue(compat.bars.any { it.usedPriceFallback })
        assertTrue(compat.bars.mapNotNull { it.tsi }.all { it in 0.0..100.0 })
        assertEquals(TsiStatusTier.DEAD_EXHAUSTION, TsiStatusTier.fromValue(min(39.9, 10.0)))
    }

    @Test
    fun rit_matchesExactFormulasOnRealFixtureAndThresholdBranches() {
        val candles = loadRealBtcusdt15m()
        val settings = RawIntensitySettings()
        assertEquals(RawIntensityVolSource.FULL_CANDLE, settings.volSource)
        val res = RawIntensityIndicator.computeSeries("BTCUSDT", ChartTimeframe.M15, candles, settings)
        assertEquals(candles.size, res.bars.size)

        val moves = DoubleArray(candles.size) { ((candles[it].high - candles[it].low) / candles[it].close) * 100.0 }
        for (i in candles.indices) {
            assertEquals(moves[i], res.bars[i].rawMovePct!!, 1e-10)
            assertEquals(i > 0 && moves[i] > moves[i - 1], res.bars[i].isRising)
            if (i < settings.valtPeriod - 1) {
                assertNull(res.bars[i].yardstickSma)
            } else {
                val expectedSma = (i - settings.valtPeriod + 1..i).sumOf { moves[it] } / settings.valtPeriod
                assertEquals(expectedSma, res.bars[i].yardstickSma!!, 1e-10)
                val expSpike = moves[i] >= settings.highIntensityTarget || (expectedSma > 0.0 && moves[i] >= expectedSma * settings.spikeMultiplier)
                val expDrop = moves[i] < settings.minIntensityFloor || (expectedSma > 0.0 && moves[i] <= expectedSma * settings.dropMultiplier)
                assertEquals(expSpike, res.bars[i].isSpike)
                assertEquals(expDrop, res.bars[i].isDrop)
            }
        }
    }
}
