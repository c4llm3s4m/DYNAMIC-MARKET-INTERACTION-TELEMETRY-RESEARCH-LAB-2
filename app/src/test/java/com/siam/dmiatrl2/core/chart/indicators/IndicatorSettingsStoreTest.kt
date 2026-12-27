package com.siam.dmiatrl2.core.chart.indicators

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IndicatorSettingsStoreTest {

    private class InMemoryKv : IndicatorKeyValueStore {
        val map = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun roundTripSerializationPreservesInputsVisibilityAndColors() {
        val kv = InMemoryKv()
        val store = IndicatorSettingsStore(kv)

        val customRavv = RavvSettings(
            enabled = false,
            adxLen = 21,
            adxThreshold = 30,
            showLabels = false,
            priceSource = RavvPriceSource.OHLC4,
            mult1 = 1.25,
            mult2 = 2.0,
            mult3 = 3.0,
            showBands = false,
            showClouds = false,
            showCandleColors = false,
            vwapColorHex = "#38bdf8",
            u1ColorHex = "#ffeb3b",
            u2ColorHex = "#f59e0b",
            u3ColorHex = "#ea3943",
            l1ColorHex = "#16c784",
            l2ColorHex = "#00e6ff",
            l3ColorHex = "#0055ff"
        )
        val customTsi = TsiSettings(
            enabled = true,
            targetVolPct = 2.1,
            volSource = TsiVolSource.FULL_CANDLE,
            valtPeriod = 30,
            adxLen = 20,
            adxThreshold = 25.0,
            zoneAtrMult = 2.0,
            oiLookback = 14,
            mode = TsiCalculationMode.PINE_COMPAT,
            showThresholds = false,
            strongColorHex = "#00e6ff",
            modColorHex = "#16c784",
            neutColorHex = "#f59e0b",
            deadColorHex = "#a855f7"
        )
        val customRit = RawIntensitySettings(
            enabled = true,
            volSource = RawIntensityVolSource.BODY_ONLY,
            valtPeriod = 25,
            minIntensityFloor = 0.8,
            highIntensityTarget = 3.2,
            spikeMultiplier = 2.2,
            dropMultiplier = 0.4,
            showMaLine = false,
            showThresholds = false,
            riseColorHex = "#00e6ff",
            fallColorHex = "#f59e0b",
            maColorHex = "#ffffff"
        )

        store.save(PersistedIndicatorSettings(ravv = customRavv, tsi = customTsi, rit = customRit))
        val loaded = store.load()

        assertEquals(customRavv.validated(), loaded.ravv)
        assertEquals(customTsi.validated(), loaded.tsi)
        assertEquals(customRit.validated(), loaded.rit)
        assertFalse(loaded.ravv.showBands)
        assertFalse(loaded.ravv.showClouds)
        assertFalse(loaded.ravv.showCandleColors)
        assertEquals("#38BDF8", loaded.ravv.vwapColorHex)
        assertFalse(loaded.tsi.showThresholds)
        assertEquals("#00E6FF", loaded.tsi.strongColorHex)
        assertFalse(loaded.rit.showMaLine)
        assertEquals("#FFFFFF", loaded.rit.maColorHex)
    }

    @Test
    fun validatedClampsOutOfRangeValuesAndSanitizesMalformedHex() {
        val kv = InMemoryKv()
        val store = IndicatorSettingsStore(kv)

        val saved = store.save(
            PersistedIndicatorSettings(
                ravv = RavvSettings(
                    adxLen = 999,
                    adxThreshold = -5,
                    mult1 = Double.NaN,
                    mult2 = 50.0,
                    vwapColorHex = "not-a-hex"
                ),
                tsi = TsiSettings(
                    targetVolPct = 0.0,
                    valtPeriod = 0,
                    adxLen = 500,
                    adxThreshold = 200.0,
                    zoneAtrMult = -2.0,
                    oiLookback = 999,
                    strongColorHex = "#12345"
                ),
                rit = RawIntensitySettings(
                    valtPeriod = 999,
                    minIntensityFloor = -1.0,
                    highIntensityTarget = 0.0,
                    spikeMultiplier = -3.0,
                    dropMultiplier = 99.0,
                    maColorHex = ""
                )
            )
        )

        assertEquals(RavvSettings.MAX_ADX_LEN, saved.ravv.adxLen)
        assertEquals(RavvSettings.MIN_ADX_THRESHOLD, saved.ravv.adxThreshold)
        assertEquals(RavvSettings.DEFAULT_MULT_1, saved.ravv.mult1, 1e-9)
        assertEquals(RavvSettings.MAX_MULT, saved.ravv.mult2, 1e-9)
        assertEquals(RavvSettings.DEFAULT_VWAP_COLOR_HEX, saved.ravv.vwapColorHex)

        assertEquals(TsiSettings.DEFAULT_TARGET_VOL_PCT, saved.tsi.targetVolPct, 1e-9)
        assertEquals(TsiSettings.MIN_PERIOD, saved.tsi.valtPeriod)
        assertEquals(TsiSettings.MAX_ADX_LEN, saved.tsi.adxLen)
        assertEquals(99.0, saved.tsi.adxThreshold, 1e-9)
        assertEquals(TsiSettings.DEFAULT_ZONE_ATR_MULT, saved.tsi.zoneAtrMult, 1e-9)
        assertEquals(TsiSettings.MAX_PERIOD, saved.tsi.oiLookback)
        assertEquals(TsiSettings.DEFAULT_STRONG_COLOR_HEX, saved.tsi.strongColorHex)

        assertEquals(RawIntensitySettings.MAX_PERIOD, saved.rit.valtPeriod)
        assertEquals(0.0, saved.rit.minIntensityFloor, 1e-9)
        assertEquals(RawIntensitySettings.DEFAULT_HIGH_INTENSITY_TARGET, saved.rit.highIntensityTarget, 1e-9)
        assertEquals(RawIntensitySettings.DEFAULT_SPIKE_MULTIPLIER, saved.rit.spikeMultiplier, 1e-9)
        assertEquals(RawIntensitySettings.MAX_DROP_MULT, saved.rit.dropMultiplier, 1e-9)
        assertEquals(RawIntensitySettings.DEFAULT_MA_COLOR_HEX, saved.rit.maColorHex)
    }

    @Test
    fun corruptJsonFallsBackSafelyToDefaults() {
        val kv = InMemoryKv()
        kv.putString(IndicatorSettingsStore.STORAGE_KEY, "{broken json!!!")
        val store = IndicatorSettingsStore(kv)

        val loaded = store.load()
        assertEquals(PersistedIndicatorSettings(), loaded)
        assertTrue(loaded.ravv.enabled)
        assertEquals(RavvSettings.DEFAULT_ADX_LEN, loaded.ravv.adxLen)
    }

    @Test
    fun resetRestoresOnlyTargetIndicatorAndPreservesEnabledFlag() {
        val kv = InMemoryKv()
        val store = IndicatorSettingsStore(kv)

        store.saveRavv(RavvSettings(enabled = false, adxLen = 40, showClouds = false, vwapColorHex = "#EA3943"))
        store.saveTsi(TsiSettings(enabled = true, valtPeriod = 55, showThresholds = false))

        val afterResetRavv = store.reset(IndicatorKind.RAVV)
        assertFalse(afterResetRavv.ravv.enabled)
        assertEquals(RavvSettings.DEFAULT_ADX_LEN, afterResetRavv.ravv.adxLen)
        assertTrue(afterResetRavv.ravv.showClouds)
        assertEquals(RavvSettings.DEFAULT_VWAP_COLOR_HEX, afterResetRavv.ravv.vwapColorHex)
        // TSI untouched
        assertEquals(55, afterResetRavv.tsi.valtPeriod)
        assertFalse(afterResetRavv.tsi.showThresholds)

        val afterResetAll = store.resetAll()
        assertEquals(PersistedIndicatorSettings(), afterResetAll)
    }
}
