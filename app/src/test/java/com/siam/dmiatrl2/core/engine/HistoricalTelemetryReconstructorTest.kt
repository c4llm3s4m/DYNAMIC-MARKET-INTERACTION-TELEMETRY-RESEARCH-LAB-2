package com.siam.dmiatrl2.core.engine

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.chart.HistoricalFundingPoint
import com.siam.dmiatrl2.core.chart.OhlcvCandle
import com.siam.dmiatrl2.core.chart.OiSample
import com.siam.dmiatrl2.core.rules.LeanRulePreset
import com.siam.dmiatrl2.core.rules.LeanTelemetryDraftBuilder
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.rules.fieldId
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoricalTelemetryReconstructorTest {

    private class FakeHistoricalDataSource(
        private val window: HistoricalWindowData
    ) : HistoricalDataSource {
        var fetchCount = 0
        override suspend fun fetchWindow(
            symbol: String,
            timeframe: ChartTimeframe,
            startTimeMs: Long,
            endTimeMs: Long,
            klineLimit: Int
        ): HistoricalWindowData {
            fetchCount++
            return window
        }
    }

    private fun buildKlines(
        count: Int,
        stepMs: Long = 15L * 60_000L,
        startOpenMs: Long = 1_798_000_000_000L,
        basePrice: Double = 0.50,
        withTaker: Boolean = true
    ): List<OhlcvCandle> = (0 until count).map { i ->
        val openMs = startOpenMs + i * stepMs
        val closeMs = openMs + stepMs - 1L
        val p = basePrice + i * 0.002
        OhlcvCandle(
            openTimeMs = openMs,
            closeTimeMs = closeMs,
            open = p,
            high = p + 0.005,
            low = p - 0.004,
            close = p + 0.001,
            volume = 100_000.0 + i * 1_000.0,
            isClosed = true,
            takerBuyBaseVolume = if (withTaker) 55_000.0 + i * 500.0 else null
        )
    }

    @Test
    fun futureBarsAndMetricsAreStrictlyExcluded() = runBlocking {
        val allKlines = buildKlines(count = 40)
        val target = allKlines[29] // 10 future bars exist after index 29!
        val futureKlines = allKlines.mapIndexed { idx, k ->
            if (idx > 29) k.copy(open = 999.0, high = 999.0, low = 999.0, close = 999.0, volume = 99_999_999.0) else k
        }
        val oiSamples = listOf(
            OiSample("ADAUSDT", "15m", allKlines[28].closeTimeMs, 100_000_000.0, 55_000_000.0),
            OiSample("ADAUSDT", "15m", target.closeTimeMs, 101_000_000.0, 56_000_000.0),
            OiSample("ADAUSDT", "15m", allKlines[30].closeTimeMs, 999_000_000.0, 999_000_000.0) // future!
        )
        val funding = listOf(
            HistoricalFundingPoint("ADAUSDT", target.closeTimeMs - 3_600_000L, 0.0001),
            HistoricalFundingPoint("ADAUSDT", target.closeTimeMs + 3_600_000L, 0.99) // future!
        )
        val source = FakeHistoricalDataSource(
            HistoricalWindowData(
                klines = futureKlines,
                openInterestHist = oiSamples,
                topTraderPosition = listOf(
                    EngineRatioPoint(target.closeTimeMs - 900_000L, 0.6, 0.4, 1.5),
                    EngineRatioPoint(allKlines[30].closeTimeMs, 0.99, 0.01, 99.0) // future!
                ),
                fundingHistory = funding
            )
        )
        val reconstructor = HistoricalTelemetryReconstructor(source)
        val res = reconstructor.reconstruct(
            symbol = "ADAUSDT",
            timeframe = ChartTimeframe.M15,
            targetBarOpenTimeMs = target.openTimeMs,
            targetBarCloseTimeMs = target.closeTimeMs,
            nowMs = target.closeTimeMs + 60_000L
        )
        val snap = res.snapshot
        assertEquals(ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED, snap.provenance)
        assertEquals(target.openTimeMs, snap.barOpenTimeMs)
        assertEquals(target.closeTimeMs, snap.barCloseTimeMs)
        assertEquals(target.close, snap.numericValues["LIVE_PRICE"] ?: Double.NaN, 1e-9)
        // Future funding (99%) must NEVER leak in
        assertEquals(0.01, snap.numericValues["FUNDING_RATE"] ?: Double.NaN, 1e-9)
        // Live-only fields must be absent & flagged in missingFields
        for (liveOnly in HistoricalTelemetryReconstructor.LIVE_ONLY_FIELDS) {
            assertNull("$liveOnly should not be fabricated historically", snap.numericValues[liveOnly])
            assertTrue("$liveOnly should be in missingFields", liveOnly in snap.missingFields)
        }
        assertEquals(TelemetryAvailability.PARTIAL, snap.availability)
    }

    @Test
    fun missingOver30dOiAndRatiosPopulateMissingFieldsWithoutZeroCoercion() = runBlocking {
        val klines = buildKlines(count = 30, withTaker = false)
        val target = klines.last()
        val source = FakeHistoricalDataSource(
            HistoricalWindowData(
                klines = klines,
                openInterestHist = emptyList(),
                topTraderPosition = emptyList(),
                globalLongShort = emptyList(),
                fundingHistory = emptyList()
            )
        )
        val reconstructor = HistoricalTelemetryReconstructor(source)
        val fortyDaysLater = target.closeTimeMs + 40L * 24L * 60L * 60L * 1_000L
        val res = reconstructor.reconstruct(
            symbol = "XRPUSDT",
            timeframe = ChartTimeframe.M15,
            targetBarOpenTimeMs = target.openTimeMs,
            targetBarCloseTimeMs = target.closeTimeMs,
            nowMs = fortyDaysLater
        )
        assertTrue(res.retentionLimited)
        val snap = res.snapshot
        for (field in listOf("OI_DELTA_PCT", "OI_20B_PCT", "SMPE_RATIO", "FUNDING_RATE", "DELTA_PCT")) {
            assertNull("$field must be omitted when missing", snap.numericValues[field])
            assertTrue("$field must appear in missingFields", field in snap.missingFields)
        }
    }

    @Test
    fun cachesBySymbolTimeframeAndBarOpenTimeAndSeedsDisabledMethod3Draft() = runBlocking {
        val klines = buildKlines(count = 25)
        val target = klines.last()
        val source = FakeHistoricalDataSource(HistoricalWindowData(klines = klines))
        val reconstructor = HistoricalTelemetryReconstructor(source)

        val first = reconstructor.reconstruct("ADAUSDT", ChartTimeframe.M15, target.openTimeMs, target.closeTimeMs)
        val second = reconstructor.reconstruct("adausdt", ChartTimeframe.M15, target.openTimeMs, target.closeTimeMs)
        assertEquals(1, source.fetchCount)
        assertFalse(first.fromCache)
        assertTrue(second.fromCache)
        assertEquals(first.snapshot.observationId, second.snapshot.observationId)

        val session = LeanTelemetryDraftBuilder.sessionFromSnapshot(first.snapshot)
        // Missing fields must never be selectable or become rule conditions
        assertFalse("MARK_INDEX_BASIS" in session.candidates.filter { it.available }.map { it.spec.id })
        assertFalse("OI_DELTA_STREAK_SCANS" in session.candidates.filter { it.available }.map { it.spec.id })
        val presetIds = LeanTelemetryDraftBuilder.presetFieldIds(LeanRulePreset.CORE_V5, session)
        val draft = LeanTelemetryDraftBuilder.buildRuleRecord(session, presetIds, direction = RuleDirection.BEARISH)
        assertFalse(draft.enabled)
        assertEquals(ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED, draft.metadata.provenance?.source)
        assertEquals(target.closeTimeMs, draft.metadata.provenance?.referenceTimestampMs)
        // Defaults symbolScope to null (All Symbols) while preserving originating symbol strictly in provenance.
        assertEquals(null, draft.symbolScope)
        assertEquals("ADAUSDT", draft.metadata.provenance?.symbol)
        assertEquals(ChartTimeframe.M15, draft.timeframeScope)
        val fieldIds = draft.rule.conditions.all.map { it.fieldId }
        assertFalse("MARK_INDEX_BASIS" in fieldIds)
        assertFalse("OI_DELTA_STREAK_SCANS" in fieldIds)

        // LocalCaptureMatcher accepts reconstructed snapshots with exact timestamp match
        val resolution = LocalCaptureMatcher.resolveCapture(
            candidates = listOf(first.snapshot),
            targetSymbol = "ADAUSDT",
            targetTimeframe = "15m",
            candleOpenTimeMs = target.openTimeMs,
            candleCloseTimeMs = target.closeTimeMs,
            isCandleClosed = true
        )
        assertEquals(ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED, resolution.provenance)
        assertNotNull(resolution.matchedSnapshot)
    }

    @Test
    fun oneMinuteTimeframeRecordsClampedOiPeriodMetadata() = runBlocking {
        val klines = buildKlines(count = 25, stepMs = 60_000L)
        val target = klines.last()
        val source = FakeHistoricalDataSource(HistoricalWindowData(klines = klines))
        val reconstructor = HistoricalTelemetryReconstructor(source)
        val res = reconstructor.reconstruct("ADAUSDT", ChartTimeframe.M1, target.openTimeMs, target.closeTimeMs)
        assertEquals("5m", res.clampedOiPeriod)
        assertTrue(res.statusNote.contains("1m→5m"))
    }
}
