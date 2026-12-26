package com.siam.dmiatrl2.core.market

import com.siam.dmiatrl2.core.chart.MarketSymbol
import kotlinx.serialization.Serializable
import java.util.Locale

/**
 * Scan scope modes for LocalMarketScheduler.
 * None of these impose an artificial 12-symbol ceiling.
 */
enum class ScanScopeMode(val label: String) {
    CUSTOM_WATCHLIST("Custom"),
    TOP_BY_VOLUME("Top N"),
    FULL_UNIVERSE("Universe")
}

/**
 * Persisted snapshot of active perpetual futures discovered from `/fapi/v1/exchangeInfo`
 * (optionally enriched with 24h quote volume from `/fapi/v1/ticker/24hr`).
 */
@Serializable
data class MarketUniverseSnapshot(
    val quoteAsset: String = "USDT",
    val symbols: List<MarketSymbol> = emptyList(),
    val fetchedAtMs: Long = 0L,
    val quoteVolume24hBySymbol: Map<String, Double> = emptyMap()
) {
    fun isStale(nowMs: Long, maxAgeMs: Long = DEFAULT_MAX_AGE_MS): Boolean =
        symbols.isEmpty() || fetchedAtMs <= 0L || (nowMs - fetchedAtMs) > maxAgeMs

    companion object {
        const val DEFAULT_MAX_AGE_MS = 6 * 60 * 60 * 1_000L // 6 hours
    }
}

/**
 * Pure-Kotlin symbol ordering, filtering, and scope resolution helper.
 */
object MarketUniverseSelector {

    val TOP_N_PRESETS = listOf(15, 25, 50, 100)

    /**
     * Resolves the ordered list of symbols to scan for the given [ScanScopeMode].
     * - [ScanScopeMode.CUSTOM_WATCHLIST]: preserves ALL valid unique symbols (no 12-symbol cap).
     * - [ScanScopeMode.TOP_BY_VOLUME]: ranks the active universe by 24h quote volume desc, then symbol asc, returning up to [topN].
     * - [ScanScopeMode.FULL_UNIVERSE]: returns every discovered active perpetual symbol (volume desc if known, else symbol asc).
     */
    fun resolveScanSymbols(
        mode: ScanScopeMode,
        customWatchlist: List<String>,
        universe: List<MarketSymbol>,
        quoteVolume24hBySymbol: Map<String, Double>,
        topN: Int = 25
    ): List<String> {
        return when (mode) {
            ScanScopeMode.CUSTOM_WATCHLIST -> {
                customWatchlist
                    .map { it.trim().uppercase(Locale.US) }
                    .filter { it.isNotEmpty() }
                    .distinct()
            }
            ScanScopeMode.TOP_BY_VOLUME -> {
                sortUniverseByVolume(universe, quoteVolume24hBySymbol)
                    .map { it.symbol }
                    .take(topN.coerceAtLeast(1))
            }
            ScanScopeMode.FULL_UNIVERSE -> {
                sortUniverseByVolume(universe, quoteVolume24hBySymbol)
                    .map { it.symbol }
            }
        }
    }

    fun sortUniverseByVolume(
        universe: List<MarketSymbol>,
        quoteVolume24hBySymbol: Map<String, Double>
    ): List<MarketSymbol> {
        return universe.sortedWith(
            compareByDescending<MarketSymbol> { quoteVolume24hBySymbol[it.symbol] ?: -1.0 }
                .thenBy { it.symbol }
        )
    }

    /**
     * Filters and sorts symbols for the Chart symbol picker:
     * exact/prefix matches first, then substring matches, each ordered by 24h volume desc.
     */
    fun filterForPicker(
        universe: List<MarketSymbol>,
        query: String,
        quoteVolume24hBySymbol: Map<String, Double>
    ): List<MarketSymbol> {
        val q = query.trim().uppercase(Locale.US)
        if (q.isEmpty()) return sortUniverseByVolume(universe, quoteVolume24hBySymbol)
        val matching = universe.filter {
            it.symbol.contains(q) || it.baseAsset.contains(q)
        }
        return matching.sortedWith(
            compareBy<MarketSymbol>(
                {
                    when {
                        it.symbol == q || it.baseAsset == q -> 0
                        it.symbol.startsWith(q) || it.baseAsset.startsWith(q) -> 1
                        else -> 2
                    }
                }
            ).thenByDescending { quoteVolume24hBySymbol[it.symbol] ?: -1.0 }
                .thenBy { it.symbol }
        )
    }

    fun formatCompactUsdVolume(quoteVolUsd: Double?): String? {
        if (quoteVolUsd == null || !quoteVolUsd.isFinite() || quoteVolUsd <= 0.0) return null
        return when {
            quoteVolUsd >= 1_000_000_000.0 -> String.format(Locale.US, "$%.1fB", quoteVolUsd / 1_000_000_000.0)
            quoteVolUsd >= 1_000_000.0 -> String.format(Locale.US, "$%.0fM", quoteVolUsd / 1_000_000.0)
            quoteVolUsd >= 1_000.0 -> String.format(Locale.US, "$%.0fK", quoteVolUsd / 1_000.0)
            else -> String.format(Locale.US, "$%.0f", quoteVolUsd)
        }
    }
}
