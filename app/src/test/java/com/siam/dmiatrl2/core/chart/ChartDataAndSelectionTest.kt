package com.siam.dmiatrl2.core.chart

import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.ProviderHealthMapper
import com.siam.dmiatrl2.core.telemetry.ProviderHealthState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartDataAndSelectionTest {

    private fun bar(idx: Int, close: Double = 100.0 + idx, isClosed: Boolean = true, tf: ChartTimeframe = ChartTimeframe.M15): OhlcvCandle {
        val t0 = 1_700_000_000_000L + idx * tf.durationMs
        return OhlcvCandle(t0, t0 + tf.durationMs - 1L, close - 0.5, close + 1.0, close - 1.0, close, 50.0, isClosed)
    }

    @Test
    fun candleWindowMergerDeduplicatesProtectsClosedBarsAndDetectsGaps() {
        val existing = listOf(bar(0), bar(1), bar(2, isClosed = true), bar(3, isClosed = false))
        // Incoming attempts to downgrade bar(2) to forming and skips bar(4) -> gap between 3 and 5
        val incoming = listOf(bar(2, isClosed = false), bar(3, close = 110.0, isClosed = true), bar(5, isClosed = false))
        val merged = CandleWindowMerger.merge(existing, incoming, ChartTimeframe.M15)

        assertEquals(4, merged.closedCandles.size)
        assertTrue(merged.closedCandles.first { it.openTimeMs == bar(2).openTimeMs }.isClosed)
        assertEquals(110.0, merged.closedCandles.last().close, 1e-9)
        assertNotNull(merged.formingCandle)
        assertEquals(bar(5).openTimeMs, merged.formingCandle!!.openTimeMs)
        assertEquals(1, merged.gaps.size)
        assertEquals(1, merged.gaps.single().missingBars)
    }

    @Test
    fun chartSelectionModelsPreserveDistinctSemantics() {
        val candles = listOf(bar(0), bar(1), bar(3)) // gap at index 2
        val candleSel = CandleWindowMerger.buildCandleSelection("BTCUSDT", ChartTimeframe.M15, candles[1])
        assertEquals("BTCUSDT", candleSel.symbol)
        assertEquals(candles[1].openTimeMs, candleSel.openTimeMs)
        assertTrue(candleSel.isClosed)

        val priceSel: ChartSelection = ChartSelection.PriceLevelSelection(
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            price = 95_000.0,
            selectedAtMs = 1_700_000_000_000L,
            contextTimestampMs = candles[1].openTimeMs
        )
        assertFalse(priceSel is ChartSelection.CandleSelection)
        assertEquals(95_000.0, (priceSel as ChartSelection.PriceLevelSelection).price, 1e-9)

        val rangeSel = CandleWindowMerger.buildRangeSelection(
            "BTCUSDT", ChartTimeframe.M15, candles,
            firstOpenTimeMs = candles[2].openTimeMs, // intentionally reversed order
            secondOpenTimeMs = candles[0].openTimeMs,
            firstPrice = candles[2].close,
            secondPrice = candles[0].close
        )
        assertEquals(candles[0].openTimeMs, rangeSel.startTimestampMs)
        assertEquals(candles[2].openTimeMs, rangeSel.endTimestampMs)
        assertEquals(3, rangeSel.barCount)
        assertEquals(1, rangeSel.gapCount)
    }

    @Test
    fun oiPaginatorRespects30dRetentionCutoffAndStopsCleanly() = runTest {
        val nowMs = 1_798_200_000_000L
        val cutoff = OiSample.retentionCutoffMs(nowMs)
        val tooOld = cutoff - 86_400_000L

        val result = BinanceOiPaginator.fetchBackwardToTarget(
            oldestNeededMs = tooOld,
            nowMs = nowMs,
            maxPages = 3
        ) { _, _ ->
            listOf(
                OiSample("BTCUSDT", "15m", tooOld + 1_000L, 100.0), // before cutoff -> filtered out
                OiSample("BTCUSDT", "15m", cutoff + 60_000L, 150.0) // valid
            )
        }
        assertTrue(result.predates30dRetention)
        assertEquals(1, result.samples.size)
        assertEquals(150.0, result.samples.single().openInterestContracts, 1e-9)
        assertTrue(result.hitRetentionBoundary)
    }

    @Test
    fun unavailableIpcAndChartOnlyRecordNeverFabricateScannerTelemetry() {
        val notInstalled = ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PACKAGE_NOT_INSTALLED, 1000L)
        val denied = ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PERMISSION_DENIED, 1000L)
        val noData = ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND, 1000L)
        assertEquals(ProviderHealthState.NOT_INSTALLED, notInstalled.state)
        assertEquals(ProviderHealthState.PERMISSION_DENIED, denied.state)
        assertEquals(ProviderHealthState.NO_DATA, noData.state)

        val record = ChartObservationRecord(
            observationId = "c-1",
            symbol = "BTCUSDT",
            timeframe = ChartTimeframe.M15,
            barOpenTimeMs = 1000L,
            barCloseTimeMs = 899_999L,
            capturedAtMs = 900_000L,
            open = 100.0, high = 101.0, low = 99.0, close = 100.5, volume = 20.0,
            isClosed = true
        )
        assertEquals(ObservationProvenance.DMIATRL2_CHART_ONLY, record.provenance)
        assertNull(OiSample.supportedBinancePeriod(ChartTimeframe.M1))
        assertEquals("5m", OiSample.clampedBinancePeriod(ChartTimeframe.M1))
    }
}
