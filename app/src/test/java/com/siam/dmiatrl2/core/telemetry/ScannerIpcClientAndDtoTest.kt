package com.siam.dmiatrl2.core.telemetry

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ScannerIpcClientAndDtoTest {

    @Test
    fun `strict query param URI builder never clamps 1m to 5m and ignores invalid limit`() {
        val q = TelemetryQuery(symbol = " btcusdt ", timeframe = "1m", sinceMs = 1_700_000_000_000L, limit = 0)
        val uri = ScannerIpcContract.snapshotUri(q)
        assertTrue(uri.contains("symbol=BTCUSDT"))
        assertTrue(uri.contains("timeframe=1m"))
        assertFalse("1m must never be clamped to 5m", uri.contains("timeframe=5m"))
        assertTrue(uri.contains("sinceMs=1700000000000"))
        assertFalse("limit<=0 must be ignored", uri.contains("limit="))

        val eventsUri = ScannerIpcContract.eventsUri(TelemetryQuery(limit = 25))
        assertEquals("content://com.siam.perpradarscanner.telemetry/events?limit=25", eventsUri)
        assertEquals("content://com.siam.perpradarscanner.telemetry/ml_harvest", ScannerIpcContract.mlHarvestUri())
    }

    @Test
    fun `health DTO parses exact PerpRadarScanner fields and maps freshness honestly`() {
        val raw = """
            {
              "appVersion": "1.2.3",
              "generatedAtMs": 1000000,
              "isScanning": true,
              "lastScanCompletedAtMs": 950000,
              "lastCompletedScanLagMs": 50000,
              "activeTimeframes": ["5m", "15m"],
              "universeSymbolCount": 25,
              "snapshotRowCount": 50,
              "mlHarvestSchemaVersion": 4,
              "mlHarvestHeaderFingerprint": "abcdef123456",
              "mlHarvestEnabled": true,
              "mlHarvestActiveUtcDate": "2026-12-25",
              "wsState": "CONNECTED",
              "runtimeAvailable": true
            }
        """.trimIndent()
        val dto = ScannerIpcJson.json.decodeFromString(TelemetryHealthDto.serializer(), raw)
        assertEquals(4, dto.mlHarvestSchemaVersion)
        assertEquals(50, dto.snapshotRowCount)
        assertEquals(listOf("5m", "15m"), dto.activeTimeframes)

        val fresh = TelemetryHealthDtoMapper.toStatus(dto, checkedAtMs = 1_000_000L, staleThresholdMs = 180_000L)
        assertEquals(ProviderHealthState.CONNECTED, fresh.state)

        val stale = TelemetryHealthDtoMapper.toStatus(
            dto.copy(lastCompletedScanLagMs = 250_000L),
            checkedAtMs = 1_000_000L,
            staleThresholdMs = 180_000L
        )
        assertEquals(ProviderHealthState.STALE, stale.state)
    }

    @Test
    fun `snapshot row strictly rejects historical candle mismatch, stale row, and wrong timeframe`() {
        val raw = """
            {
              "generatedAtMs": 2000000,
              "schemaVersion": 4,
              "query": {"symbol": "BTCUSDT", "timeframe": "5m"},
              "count": 1,
              "rows": [{
                "symbol": "BTCUSDT",
                "timeframe": "5m",
                "barOpenTimeMs": 1700000,
                "barCloseTimeMs": 1999999,
                "activeBarOpenTimeMs": 2000000,
                "activeBarCloseTimeMs": 2299999,
                "capturedAtMs": 2000500,
                "captureLagMs": 501,
                "ageMs": 500,
                "isStale": false,
                "hasClosedBar": true,
                "latestClosedIsLastCandle": false,
                "klineCount": 50,
                "isWarmupComplete": true,
                "livePrice": 95123.5,
                "struct": 72,
                "tact": 65,
                "inv": 58,
                "crowd": 40,
                "trade": 70,
                "oiDeltaPct": null,
                "confirmedStage": "EARLY_BULL",
                "oiRegime": "LONG BUILDUP",
                "flowRegime": "ACCUMULATION",
                "isCleanBull": true
              }]
            }
        """.trimIndent()
        val resp = ScannerIpcJson.json.decodeFromString(TelemetrySnapshotResponseDto.serializer(), raw)
        assertEquals(1, resp.rows.size)
        val row = resp.rows.first()

        // Exact closed bar match -> true
        assertTrue(row.matchesChartCandle("BTCUSDT", "5m", 1_700_000L, 1_999_999L, isCandleClosed = true))
        // Strict timeframe check -> "1m" != "5m"
        assertFalse(row.matchesChartCandle("BTCUSDT", "1m", 1_700_000L, 1_999_999L, isCandleClosed = true))
        // Older historical candle -> NEVER substituted
        assertFalse(row.matchesChartCandle("BTCUSDT", "5m", 1_400_000L, 1_699_999L, isCandleClosed = true))
        // Stale row -> rejected
        assertFalse(row.copy(isStale = true).matchesChartCandle("BTCUSDT", "5m", 1_700_000L, 1_999_999L, isCandleClosed = true))

        // Null numeric stays missing (never coerced to 0.0)
        val snap = row.toTelemetrySnapshot()
        assertEquals(ObservationProvenance.SCANNER_IPC_LIVE, snap.provenance)
        assertNull(snap.numericValues["OI_DELTA_PCT"])
        assertTrue("OI_DELTA_PCT" in snap.missingFields)
        assertNotNull(snap.numericValues["STRUCT"])
    }

    @Test
    fun `streaming ML Harvest importer resolves columns by header name and rejects missing required headers`() = runBlocking {
        val validCsv = """
            timeframe,symbol,schemaVersion,barOpenTimeMs,barCloseTimeMs,close,oiDeltaPct,confirmedStage
            15m,ETHUSDT,4,1000,2000,3200.5,1.25,BULL_TREND
        """.trimIndent()
        val snaps = ArrayList<TelemetrySnapshot>()
        val ok = StreamingMlHarvestImporter().importStream(
            ByteArrayInputStream(validCsv.toByteArray(Charsets.UTF_8)),
            "sample.csv"
        ) { snaps.add(it) }
        assertNull(ok.error)
        assertEquals(1, ok.rowsImported)
        assertEquals(4, ok.schemaVersion)
        assertEquals(ObservationProvenance.SCANNER_IMPORTED_ARCHIVE, snaps.first().provenance)
        assertEquals(3200.5, snaps.first().numericValues["LIVE_PRICE"]!!, 1e-6)
        assertEquals("BULL_TREND", snaps.first().enumValues["CONFIRMED_STAGE"])

        val badCsv = "symbol,close\nBTCUSDT,50000\n"
        val bad = StreamingMlHarvestImporter().importStream(
            ByteArrayInputStream(badCsv.toByteArray(Charsets.UTF_8)),
            "bad.csv"
        ) { }
        assertNotNull(bad.error)
        assertEquals(0, bad.rowsImported)
    }
}
