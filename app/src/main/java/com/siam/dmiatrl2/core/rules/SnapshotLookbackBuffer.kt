package com.siam.dmiatrl2.core.rules

import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import java.util.Locale

/**
 * Bounded per-`(symbol, timeframe)` chronological ring buffer of closed [TelemetrySnapshot]s.
 *
 * Separate from `TelemetryHistoryBuffer` (60-symbol LRU engine state) so 517-perpetual sweeps
 * retain genuine lookback history for `DELTA_GTE`, `DELTA_LTE`, `BECAME`, and `CHANGED_FROM_TO`.
 */
class SnapshotLookbackBuffer(
    private val maxBarsPerSeries: Int = DEFAULT_MAX_BARS_PER_SERIES,
    private val maxSeries: Int = DEFAULT_MAX_SERIES
) {
    private data class SeriesKey(val symbol: String, val timeframe: String)

    private val series = object : LinkedHashMap<SeriesKey, ArrayList<TelemetrySnapshot>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SeriesKey, ArrayList<TelemetrySnapshot>>?): Boolean =
            size > maxSeries.coerceAtLeast(1)
    }

    /**
     * Inserts or updates [snapshot] in chronological order by `(barCloseTimeMs, capturedAtMs)`
     * and returns the current bounded history window ending with the latest bar.
     */
    @Synchronized
    fun recordAndWindow(snapshot: TelemetrySnapshot): List<TelemetrySnapshot> {
        val key = SeriesKey(
            snapshot.symbol.trim().uppercase(Locale.US),
            snapshot.timeframe.trim().lowercase(Locale.US)
        )
        val list = series.getOrPut(key) { ArrayList(maxBarsPerSeries.coerceAtMost(32)) }
        val ts = snapshot.barCloseTimeMs.takeIf { it > 0L } ?: snapshot.capturedAtMs
        val existingIdx = list.indexOfFirst {
            (it.barCloseTimeMs.takeIf { c -> c > 0L } ?: it.capturedAtMs) == ts
        }
        if (existingIdx >= 0) {
            list[existingIdx] = snapshot
        } else {
            list.add(snapshot)
            list.sortWith(compareBy<TelemetrySnapshot>({ it.barCloseTimeMs }, { it.capturedAtMs }))
        }
        val cap = maxBarsPerSeries.coerceAtLeast(1)
        while (list.size > cap) {
            list.removeAt(0)
        }
        return list.toList()
    }

    /** Returns the chronological lookback window for `(symbol, timeframe)` without mutating state. */
    @Synchronized
    fun windowFor(symbol: String, timeframe: String): List<TelemetrySnapshot> {
        val key = SeriesKey(symbol.trim().uppercase(Locale.US), timeframe.trim().lowercase(Locale.US))
        return series[key]?.toList().orEmpty()
    }

    @Synchronized
    fun seriesCount(): Int = series.size

    @Synchronized
    fun clear() = series.clear()

    companion object {
        const val DEFAULT_MAX_BARS_PER_SERIES = 20
        const val DEFAULT_MAX_SERIES = 2_500
    }
}
