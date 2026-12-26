package com.siam.dmiatrl2.core.chart

import kotlinx.coroutines.delay
import okhttp3.Interceptor
import okhttp3.Response
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class RateLimitMode {
    NORMAL,
    PACED,
    PAUSED,
    BACKOFF_429,
    BANNED_418
}

data class RateLimitSnapshot(
    val usedWeight1m: Int,
    val weightLimit1m: Int,
    val mode: RateLimitMode,
    val pauseUntilMs: Long,
    val lastUpdatedMs: Long
)

/**
 * Pure-Kotlin Binance Futures REST rate limiter (2,400 weight / 1m ceiling).
 * - Tracks `X-MBX-USED-WEIGHT-1M` response header.
 * - Soft-paces requests at 1,800 weight/min (75%).
 * - Pauses new calls globally at 2,000 weight/min (83.3%) until the next minute boundary.
 * - Honors `Retry-After` on HTTP 429 and escalates safely on HTTP 418 IP ban.
 *
 * Zero Android/UI imports so it can be unit tested deterministically on the JVM.
 */
class BinanceRateLimiter(
    val weightLimit1m: Int = DEFAULT_WEIGHT_LIMIT_1M,
    private val softPaceThreshold: Int = DEFAULT_SOFT_PACE_THRESHOLD,
    private val hardPauseThreshold: Int = DEFAULT_HARD_PAUSE_THRESHOLD,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) }
) {
    private val usedWeight = AtomicInteger(0)
    private val pauseUntilMs = AtomicLong(0L)
    private val lastUpdatedMs = AtomicLong(0L)
    private val mode = AtomicReference(RateLimitMode.NORMAL)

    fun snapshot(): RateLimitSnapshot = RateLimitSnapshot(
        usedWeight1m = usedWeight.get(),
        weightLimit1m = weightLimit1m,
        mode = mode.get(),
        pauseUntilMs = pauseUntilMs.get(),
        lastUpdatedMs = lastUpdatedMs.get()
    )

    fun recordResponseHeaders(
        httpCode: Int,
        usedWeightHeader: String?,
        retryAfterHeader: String?
    ) {
        val now = clockMs()
        lastUpdatedMs.set(now)

        usedWeightHeader?.trim()?.toIntOrNull()?.takeIf { it >= 0 }?.let { w ->
            usedWeight.set(w)
        }

        when (httpCode) {
            418 -> {
                val retrySec = retryAfterHeader?.trim()?.toLongOrNull()?.coerceAtLeast(60L) ?: 120L
                pauseUntilMs.set(now + retrySec * 1_000L)
                mode.set(RateLimitMode.BANNED_418)
            }
            429 -> {
                val retrySec = retryAfterHeader?.trim()?.toLongOrNull()?.coerceAtLeast(5L) ?: 30L
                pauseUntilMs.set(now + retrySec * 1_000L)
                mode.set(RateLimitMode.BACKOFF_429)
            }
            else -> {
                val w = usedWeight.get()
                when {
                    w >= hardPauseThreshold -> {
                        val msToNextMin = (60_000L - (now % 60_000L)).coerceIn(2_000L, 60_000L)
                        pauseUntilMs.set(now + msToNextMin)
                        mode.set(RateLimitMode.PAUSED)
                    }
                    w >= softPaceThreshold -> {
                        mode.set(RateLimitMode.PACED)
                    }
                    else -> {
                        if (now >= pauseUntilMs.get()) {
                            mode.set(RateLimitMode.NORMAL)
                        }
                    }
                }
            }
        }
    }

    /** Computes wait delay (ms) required before dispatching the next request. */
    fun requiredDelayMs(): Long {
        val now = clockMs()
        val pause = pauseUntilMs.get()
        if (pause > now) {
            return (pause - now).coerceAtMost(MAX_SINGLE_WAIT_MS)
        }
        return when (mode.get()) {
            RateLimitMode.PACED -> SOFT_PACE_DELAY_MS
            RateLimitMode.PAUSED, RateLimitMode.BACKOFF_429, RateLimitMode.BANNED_418 -> {
                // Pause elapsed — allow resuming cleanly
                mode.set(RateLimitMode.NORMAL)
                0L
            }
            RateLimitMode.NORMAL -> 0L
        }
    }

    fun awaitPermitIfNeeded() {
        val wait = requiredDelayMs()
        if (wait > 0L) {
            sleepMs(wait)
        }
    }

    /** Coroutine-friendly cancellable rate-limit wait (used between multi-symbol sweep steps). */
    suspend fun awaitPermitCancellable() {
        while (true) {
            val wait = requiredDelayMs()
            if (wait <= 0L) return
            delay(wait.coerceAtMost(MAX_SINGLE_WAIT_MS))
        }
    }

    val interceptor: Interceptor = Interceptor { chain ->
        awaitPermitIfNeeded()
        val response: Response = chain.proceed(chain.request())
        recordResponseHeaders(
            httpCode = response.code,
            usedWeightHeader = response.header(HEADER_USED_WEIGHT_1M),
            retryAfterHeader = response.header(HEADER_RETRY_AFTER)
        )
        response
    }

    companion object {
        const val HEADER_USED_WEIGHT_1M = "X-MBX-USED-WEIGHT-1M"
        const val HEADER_RETRY_AFTER = "Retry-After"
        const val DEFAULT_WEIGHT_LIMIT_1M = 2_400
        const val DEFAULT_SOFT_PACE_THRESHOLD = 1_800
        const val DEFAULT_HARD_PAUSE_THRESHOLD = 2_000
        const val SOFT_PACE_DELAY_MS = 250L
        const val MAX_SINGLE_WAIT_MS = 120_000L
    }
}
