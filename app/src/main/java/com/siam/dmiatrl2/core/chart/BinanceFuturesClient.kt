package com.siam.dmiatrl2.core.chart

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

data class OiPaginationResult(
    val samples: List<OiSample>,
    val pagesFetched: Int,
    val predates30dRetention: Boolean,
    val hitRetentionBoundary: Boolean
)

/**
 * Pure parsers for public Binance USD-M Futures REST responses.
 * Strictly separates closed vs. forming candles and skips malformed/non-finite entries.
 */
object BinanceParsers {
    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Serializable
    private data class ExchangeInfoDto(val symbols: List<ExchangeSymbolDto> = emptyList())

    @Serializable
    private data class ExchangeSymbolDto(
        val symbol: String = "",
        val baseAsset: String = "",
        val quoteAsset: String = "",
        val contractType: String = "",
        val status: String = "",
        val pricePrecision: Int = 2,
        val filters: List<FilterDto> = emptyList()
    )

    @Serializable
    private data class FilterDto(val filterType: String = "", val tickSize: String? = null)

    @Serializable
    private data class OpenInterestHistDto(
        val symbol: String = "",
        val sumOpenInterest: String = "0",
        val sumOpenInterestValue: String = "0",
        val timestamp: Long = 0L
    )

    @Serializable
    private data class LiveOpenInterestDto(
        val symbol: String = "",
        val openInterest: String = "0",
        val time: Long = 0L
    )

    fun parseRestKlines(
        body: String,
        referenceNowMs: Long = System.currentTimeMillis()
    ): List<OhlcvCandle> {
        val root: JsonArray = runCatching { json.parseToJsonElement(body).jsonArray }.getOrNull()
            ?: return emptyList()
        val out = ArrayList<OhlcvCandle>(root.size)
        for (elem in root) {
            val arr = runCatching { elem.jsonArray }.getOrNull() ?: continue
            if (arr.size < 7) continue
            val openTime = arr[0].jsonPrimitive.content.toLongOrNull() ?: continue
            val open = arr[1].jsonPrimitive.content.toDoubleOrNull() ?: continue
            val high = arr[2].jsonPrimitive.content.toDoubleOrNull() ?: continue
            val low = arr[3].jsonPrimitive.content.toDoubleOrNull() ?: continue
            val close = arr[4].jsonPrimitive.content.toDoubleOrNull() ?: continue
            val volume = arr[5].jsonPrimitive.content.toDoubleOrNull() ?: continue
            val closeTime = arr[6].jsonPrimitive.content.toLongOrNull() ?: continue
            val isClosed = closeTime <= (referenceNowMs - CandleWindowMerger.CLOSE_SAFETY_BUFFER_MS)
            val candle = OhlcvCandle(
                openTimeMs = openTime,
                closeTimeMs = closeTime,
                open = open,
                high = high,
                low = low,
                close = close,
                volume = volume,
                isClosed = isClosed
            )
            if (candle.isValid()) out.add(candle)
        }
        return out.sortedBy { it.openTimeMs }
    }

    fun parseExchangeSymbols(body: String): List<MarketSymbol> {
        val dto = runCatching { json.decodeFromString<ExchangeInfoDto>(body) }.getOrNull()
            ?: return emptyList()
        return dto.symbols
            .asSequence()
            .filter {
                it.contractType == "PERPETUAL" &&
                    it.status == "TRADING" &&
                    it.quoteAsset == "USDT"
            }
            .map { s ->
                val rawTick = s.filters
                    .firstOrNull { it.filterType == "PRICE_FILTER" }
                    ?.tickSize
                    ?.toDoubleOrNull()
                    ?.takeIf { it > 0.0 && it.isFinite() }
                    ?: fallbackTickSize(s.pricePrecision)
                MarketSymbol(
                    symbol = s.symbol.uppercase(),
                    baseAsset = s.baseAsset.uppercase(),
                    quoteAsset = s.quoteAsset.uppercase(),
                    contractType = s.contractType,
                    pricePrecision = precisionFromTickSize(rawTick, s.pricePrecision),
                    tickSize = rawTick
                )
            }
            .sortedBy { it.symbol }
            .toList()
    }

    fun parseOpenInterestHist(body: String, fallbackSymbol: String, period: String): List<OiSample> {
        val dtos = runCatching { json.decodeFromString<List<OpenInterestHistDto>>(body) }.getOrNull()
            ?: return emptyList()
        return dtos.mapNotNull { dto ->
            val oi = dto.sumOpenInterest.toDoubleOrNull() ?: return@mapNotNull null
            val oiVal = dto.sumOpenInterestValue.toDoubleOrNull() ?: 0.0
            OiSample(
                symbol = dto.symbol.ifEmpty { fallbackSymbol }.uppercase(),
                periodApi = period,
                timestampMs = dto.timestamp,
                openInterestContracts = oi,
                openInterestValueUsd = oiVal,
                isLiveSnapshot = false
            ).takeIf { it.isValid() }
        }.sortedBy { it.timestampMs }
    }

    fun parseLiveOpenInterest(body: String, fallbackSymbol: String, period: String): OiSample? {
        val dto = runCatching { json.decodeFromString<LiveOpenInterestDto>(body) }.getOrNull()
            ?: return null
        val oi = dto.openInterest.toDoubleOrNull() ?: return null
        return OiSample(
            symbol = dto.symbol.ifEmpty { fallbackSymbol }.uppercase(),
            periodApi = period,
            timestampMs = dto.time,
            openInterestContracts = oi,
            isLiveSnapshot = true
        ).takeIf { it.isValid() }
    }

    private fun fallbackTickSize(precision: Int): Double {
        var tick = 1.0
        repeat(precision.coerceIn(0, 8)) { tick /= 10.0 }
        return tick
    }

    private fun precisionFromTickSize(tickSize: Double, fallback: Int): Int {
        if (!tickSize.isFinite() || tickSize <= 0.0) return fallback.coerceIn(0, 8)
        val p = (-log10(tickSize)).roundToInt()
        return if (abs(p) <= 8) p.coerceIn(0, 8) else fallback.coerceIn(0, 8)
    }
}

/**
 * Bounded 30-day retention backward paginator for Binance `/futures/data/openInterestHist`.
 * Never issues requests strictly before the 30-day cutoff and never fabricates missing samples.
 */
object BinanceOiPaginator {
    const val DEFAULT_MAX_PAGES = 4

    suspend fun fetchBackwardToTarget(
        oldestNeededMs: Long,
        initialEndTimeMs: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
        maxPages: Int = DEFAULT_MAX_PAGES,
        fetchPage: suspend (limit: Int, endTimeMs: Long?) -> List<OiSample>
    ): OiPaginationResult {
        val cutoffMs = OiSample.retentionCutoffMs(nowMs)
        val predatesRetention = oldestNeededMs > 0L && oldestNeededMs < cutoffMs
        val stopTargetMs = maxOf(oldestNeededMs, cutoffMs)
        val safeMaxPages = maxPages.coerceIn(1, 10)

        val collected = sortedMapOf<Long, OiSample>()
        var nextEndTimeMs: Long? = initialEndTimeMs
        var pagesFetched = 0
        var hitBoundary = false

        while (pagesFetched < safeMaxPages) {
            if (nextEndTimeMs != null && nextEndTimeMs < cutoffMs) {
                hitBoundary = true
                break
            }
            val page = fetchPage(OiSample.MAX_PAGE_LIMIT, nextEndTimeMs)
                .filter { it.isValid() }
                .sortedBy { it.timestampMs }
            pagesFetched++
            if (page.isEmpty()) {
                hitBoundary = true
                break
            }
            val oldestInPage = page.first().timestampMs
            for (s in page) {
                if (s.timestampMs >= cutoffMs) collected[s.timestampMs] = s
            }
            if (oldestInPage <= stopTargetMs) {
                if (oldestInPage <= cutoffMs) hitBoundary = true
                break
            }
            if (nextEndTimeMs != null && oldestInPage > nextEndTimeMs) {
                hitBoundary = true
                break
            }
            if (page.size < OiSample.MAX_PAGE_LIMIT) {
                hitBoundary = true
                break
            }
            val candidateEnd = oldestInPage - 1L
            if (candidateEnd < cutoffMs) {
                hitBoundary = true
                break
            }
            nextEndTimeMs = candidateEnd
        }
        return OiPaginationResult(collected.values.toList(), pagesFetched, predatesRetention, hitBoundary)
    }
}

/**
 * Lightweight public REST client for Binance USD-M Futures (`https://fapi.binance.com`).
 * Keeps `/fapi/v1/klines` native and clamps `/futures/data/` period (`"1m" -> "5m"`).
 */
class BinanceFuturesClient(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    suspend fun fetchPerpetualSymbols(): List<MarketSymbol> {
        val body = executeGet("$baseUrl/fapi/v1/exchangeInfo")
        val symbols = BinanceParsers.parseExchangeSymbols(body)
        if (symbols.isEmpty()) throw IOException("No perpetual USDT symbols returned")
        return symbols
    }

    /** Native timeframe request to `/fapi/v1/klines`. */
    suspend fun fetchKlines(
        symbol: String,
        timeframe: ChartTimeframe,
        limit: Int = DEFAULT_PAGE_LIMIT,
        endTimeMs: Long? = null
    ): List<OhlcvCandle> {
        val safeSym = symbol.trim().uppercase()
        val safeLimit = limit.coerceIn(1, MAX_KLINE_LIMIT)
        val url = buildString {
            append(baseUrl)
            append("/fapi/v1/klines?symbol=").append(safeSym)
            append("&interval=").append(timeframe.apiValue)
            append("&limit=").append(safeLimit)
            if (endTimeMs != null && endTimeMs > 0L) append("&endTime=").append(endTimeMs)
        }
        return BinanceParsers.parseRestKlines(executeGet(url))
    }

    /** `/futures/data/openInterestHist` using clamped period (`1m -> 5m` when requested). */
    suspend fun fetchOpenInterestHist(
        symbol: String,
        timeframe: ChartTimeframe,
        limit: Int = OiSample.MAX_PAGE_LIMIT,
        endTimeMs: Long? = null
    ): List<OiSample> {
        val safeSym = symbol.trim().uppercase()
        val period = OiSample.clampedBinancePeriod(timeframe)
        val safeLimit = limit.coerceIn(1, OiSample.MAX_PAGE_LIMIT)
        val url = buildString {
            append(baseUrl)
            append("/futures/data/openInterestHist?symbol=").append(safeSym)
            append("&period=").append(period)
            append("&limit=").append(safeLimit)
            if (endTimeMs != null && endTimeMs > 0L) append("&endTime=").append(endTimeMs)
        }
        return BinanceParsers.parseOpenInterestHist(executeGet(url), safeSym, period)
    }

    suspend fun fetchLiveOpenInterest(symbol: String, timeframe: ChartTimeframe): OiSample? {
        val safeSym = symbol.trim().uppercase()
        val period = OiSample.clampedBinancePeriod(timeframe)
        val body = executeGet("$baseUrl/fapi/v1/openInterest?symbol=$safeSym")
        return BinanceParsers.parseLiveOpenInterest(body, safeSym, period)
    }

    private suspend fun executeGet(url: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).get().build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} from Binance: ${text.take(160)}")
            }
            text
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://fapi.binance.com"
        const val DEFAULT_PAGE_LIMIT = 300
        const val MAX_KLINE_LIMIT = 1_500
    }
}
