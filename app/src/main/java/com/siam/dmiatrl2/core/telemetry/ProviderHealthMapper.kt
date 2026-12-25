package com.siam.dmiatrl2.core.telemetry

/**
 * Pure-Kotlin deterministic mapper converting PerpRadarScanner IPC probe outcomes
 * and payload timestamps into explicit [ProviderHealthStatus] values.
 */
object ProviderHealthMapper {

    enum class FailureKind {
        PACKAGE_NOT_INSTALLED,
        PROVIDER_MISSING,
        PERMISSION_DENIED,
        EMPTY_OR_NOT_FOUND,
        IO_OR_PARSE_ERROR
    }

    fun fromFailure(
        kind: FailureKind,
        checkedAtMs: Long,
        detail: String = ""
    ): ProviderHealthStatus = when (kind) {
        FailureKind.PACKAGE_NOT_INSTALLED,
        FailureKind.PROVIDER_MISSING -> ProviderHealthStatus(
            state = ProviderHealthState.NOT_INSTALLED,
            checkedAtMs = checkedAtMs,
            detail = detail.ifBlank { "PerpRadarScanner provider is not installed or unavailable" }
        )
        FailureKind.PERMISSION_DENIED -> ProviderHealthStatus(
            state = ProviderHealthState.PERMISSION_DENIED,
            checkedAtMs = checkedAtMs,
            detail = detail.ifBlank {
                "READ_TELEMETRY signature permission denied (apps must share signing key)"
            }
        )
        FailureKind.EMPTY_OR_NOT_FOUND -> ProviderHealthStatus(
            state = ProviderHealthState.NO_DATA,
            checkedAtMs = checkedAtMs,
            detail = detail.ifBlank { "Provider responded with no data" }
        )
        FailureKind.IO_OR_PARSE_ERROR -> ProviderHealthStatus(
            state = ProviderHealthState.ERROR,
            checkedAtMs = checkedAtMs,
            detail = detail.ifBlank { "IPC read or parse error" }
        )
    }

    /**
     * Maps a successful payload read into [ProviderHealthState.CONNECTED],
     * [ProviderHealthState.STALE], or [ProviderHealthState.NO_DATA].
     */
    fun fromPayload(
        recordCount: Int,
        latestTimestampMs: Long?,
        checkedAtMs: Long,
        staleThresholdMs: Long = ScannerIpcContract.DEFAULT_STALE_THRESHOLD_MS
    ): ProviderHealthStatus {
        if (recordCount <= 0) {
            return ProviderHealthStatus(
                state = ProviderHealthState.NO_DATA,
                checkedAtMs = checkedAtMs,
                latestTimestampMs = latestTimestampMs,
                detail = "Payload contained 0 records"
            )
        }
        if (latestTimestampMs == null || latestTimestampMs <= 0L) {
            return ProviderHealthStatus(
                state = ProviderHealthState.STALE,
                checkedAtMs = checkedAtMs,
                latestTimestampMs = null,
                detail = "Records present ($recordCount) without verifiable timestamp"
            )
        }
        val ageMs = (checkedAtMs - latestTimestampMs).coerceAtLeast(0L)
        val safeThreshold = staleThresholdMs.coerceAtLeast(0L)
        val state = if (ageMs > safeThreshold) {
            ProviderHealthState.STALE
        } else {
            ProviderHealthState.CONNECTED
        }
        return ProviderHealthStatus(
            state = state,
            checkedAtMs = checkedAtMs,
            latestTimestampMs = latestTimestampMs,
            ageMs = ageMs,
            detail = if (state == ProviderHealthState.STALE) {
                "Latest record is ${ageMs / 1000L}s old (> ${safeThreshold / 1000L}s threshold)"
            } else {
                "Connected ($recordCount records, age ${ageMs / 1000L}s)"
            }
        )
    }
}
