package com.siam.dmiatrl2.core.telemetry

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * Typed client contract wrapping PerpRadarScanner's read-only `TelemetryProvider` IPC.
 */
interface ScannerTelemetryClient {
    suspend fun checkHealth(nowMs: Long = System.currentTimeMillis()): ProviderHealthStatus
    suspend fun fetchHealth(nowMs: Long = System.currentTimeMillis()): IpcReadResult<TelemetryHealthDto>
    suspend fun fetchSnapshot(
        query: TelemetryQuery = TelemetryQuery(),
        nowMs: Long = System.currentTimeMillis()
    ): IpcReadResult<TelemetrySnapshotResponseDto>
    suspend fun fetchEvents(
        query: TelemetryQuery = TelemetryQuery(),
        nowMs: Long = System.currentTimeMillis()
    ): IpcReadResult<TelemetryEventsResponseDto>
    suspend fun fetchRulesJson(nowMs: Long = System.currentTimeMillis()): IpcReadResult<String>
    suspend fun fetchOutcomesCsv(
        query: TelemetryQuery = TelemetryQuery(),
        nowMs: Long = System.currentTimeMillis()
    ): IpcReadResult<String>
    suspend fun openTrajectoriesStream(
        query: TelemetryQuery = TelemetryQuery(),
        nowMs: Long = System.currentTimeMillis()
    ): IpcReadResult<InputStream>
    suspend fun openMlHarvestStream(
        query: TelemetryQuery = TelemetryQuery(),
        nowMs: Long = System.currentTimeMillis()
    ): IpcReadResult<InputStream>
}

/**
 * Pure mapper converting a [TelemetryHealthDto] into honest [ProviderHealthStatus].
 */
object TelemetryHealthDtoMapper {
    fun toStatus(
        dto: TelemetryHealthDto,
        checkedAtMs: Long,
        staleThresholdMs: Long = ScannerIpcContract.DEFAULT_STALE_THRESHOLD_MS
    ): ProviderHealthStatus {
        if (!dto.runtimeAvailable && dto.snapshotRowCount <= 0 && dto.lastScanCompletedAtMs <= 0L) {
            return ProviderHealthStatus(
                state = ProviderHealthState.NO_DATA,
                checkedAtMs = checkedAtMs,
                detail = "Scanner runtime unavailable (v${dto.appVersion.ifBlank { "?" }})"
            )
        }
        val latestTs = dto.lastScanCompletedAtMs.takeIf { it > 0L }
        val lag = dto.lastCompletedScanLagMs ?: latestTs?.let { (checkedAtMs - it).coerceAtLeast(0L) }
        val tfs = dto.activeTimeframes.joinToString(",").ifBlank { "none" }
        val baseDetail = "v${dto.appVersion} · ${dto.snapshotRowCount} rows · TFs [$tfs] · Harvest v${dto.mlHarvestSchemaVersion}"
        if (latestTs == null) {
            return ProviderHealthStatus(
                state = if (dto.snapshotRowCount > 0) ProviderHealthState.STALE else ProviderHealthState.NO_DATA,
                checkedAtMs = checkedAtMs,
                detail = "$baseDetail · no completed scan timestamp"
            )
        }
        val effectiveLag = lag ?: 0L
        val state = if (effectiveLag > staleThresholdMs) ProviderHealthState.STALE else ProviderHealthState.CONNECTED
        return ProviderHealthStatus(
            state = state,
            checkedAtMs = checkedAtMs,
            latestTimestampMs = latestTs,
            ageMs = effectiveLag,
            detail = "$baseDetail · lag ${effectiveLag / 1000L}s"
        )
    }
}

/**
 * Read-only Android [ContentResolver] client using `openFileDescriptor(uri, "r")`.
 * Never fabricates missing Scanner telemetry or clamps timeframe filters.
 */
class AndroidScannerTelemetryClient(
    context: Context,
    private val staleThresholdMs: Long = ScannerIpcContract.DEFAULT_STALE_THRESHOLD_MS
) : ScannerTelemetryClient {

    private val appContext = context.applicationContext

    override suspend fun checkHealth(nowMs: Long): ProviderHealthStatus {
        return when (val health = fetchHealth(nowMs)) {
            is IpcReadResult.Success -> health.health
            is IpcReadResult.Unavailable -> health.health
        }
    }

    override suspend fun fetchHealth(nowMs: Long): IpcReadResult<TelemetryHealthDto> =
        when (val res = readUtf8(ScannerIpcContract.healthUri(), nowMs)) {
            is IpcReadResult.Unavailable -> res
            is IpcReadResult.Success -> runCatching {
                val dto = ScannerIpcJson.json.decodeFromString(TelemetryHealthDto.serializer(), res.data)
                IpcReadResult.Success(
                    data = dto,
                    health = TelemetryHealthDtoMapper.toStatus(dto, nowMs, staleThresholdMs)
                )
            }.getOrElse { err ->
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.IO_OR_PARSE_ERROR,
                        nowMs,
                        "Failed to parse /health JSON: ${err.message}"
                    )
                )
            }
        }

    override suspend fun fetchSnapshot(
        query: TelemetryQuery,
        nowMs: Long
    ): IpcReadResult<TelemetrySnapshotResponseDto> =
        when (val res = readUtf8(ScannerIpcContract.snapshotUri(query), nowMs)) {
            is IpcReadResult.Unavailable -> res
            is IpcReadResult.Success -> runCatching {
                val dto = ScannerIpcJson.json.decodeFromString(TelemetrySnapshotResponseDto.serializer(), res.data)
                val latestTs = dto.rows.mapNotNull { it.barCloseTimeMs ?: it.capturedAtMs.takeIf { ts -> ts > 0L } }.maxOrNull()
                val status = if (dto.rows.isEmpty()) {
                    ProviderHealthMapper.fromPayload(0, latestTs, nowMs, staleThresholdMs)
                } else {
                    val anyFresh = dto.rows.any { !it.isStale }
                    ProviderHealthStatus(
                        state = if (anyFresh) ProviderHealthState.CONNECTED else ProviderHealthState.STALE,
                        checkedAtMs = nowMs,
                        latestTimestampMs = latestTs,
                        ageMs = latestTs?.let { (nowMs - it).coerceAtLeast(0L) },
                        detail = "${dto.count} snapshot row(s) (schema v${dto.schemaVersion})"
                    )
                }
                IpcReadResult.Success(dto, status)
            }.getOrElse { err ->
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.IO_OR_PARSE_ERROR,
                        nowMs,
                        "Failed to parse /snapshot JSON: ${err.message}"
                    )
                )
            }
        }

    override suspend fun fetchEvents(
        query: TelemetryQuery,
        nowMs: Long
    ): IpcReadResult<TelemetryEventsResponseDto> =
        when (val res = readUtf8(ScannerIpcContract.eventsUri(query), nowMs)) {
            is IpcReadResult.Unavailable -> res
            is IpcReadResult.Success -> runCatching {
                val dto = ScannerIpcJson.json.decodeFromString(TelemetryEventsResponseDto.serializer(), res.data)
                val latestTs = dto.events.maxOfOrNull { it.triggeredAtMs }
                IpcReadResult.Success(
                    data = dto,
                    health = ProviderHealthMapper.fromPayload(dto.events.size, latestTs, nowMs, staleThresholdMs)
                )
            }.getOrElse { err ->
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.IO_OR_PARSE_ERROR,
                        nowMs,
                        "Failed to parse /events JSON: ${err.message}"
                    )
                )
            }
        }

    override suspend fun fetchRulesJson(nowMs: Long): IpcReadResult<String> =
        readUtf8(ScannerIpcContract.rulesUri(), nowMs)

    override suspend fun fetchOutcomesCsv(
        query: TelemetryQuery,
        nowMs: Long
    ): IpcReadResult<String> =
        readUtf8(ScannerIpcContract.outcomesUri(query), nowMs)

    override suspend fun openTrajectoriesStream(
        query: TelemetryQuery,
        nowMs: Long
    ): IpcReadResult<InputStream> =
        openReadStream(ScannerIpcContract.trajectoriesUri(query), nowMs, "/trajectories")

    override suspend fun openMlHarvestStream(
        query: TelemetryQuery,
        nowMs: Long
    ): IpcReadResult<InputStream> =
        openReadStream(ScannerIpcContract.mlHarvestUri(query), nowMs, "/ml_harvest")

    private suspend fun openReadStream(
        uriString: String,
        nowMs: Long,
        label: String
    ): IpcReadResult<InputStream> = withContext(Dispatchers.IO) {
        val availabilityFailure = checkPackageAndProvider(nowMs)
        if (availabilityFailure != null) {
            return@withContext IpcReadResult.Unavailable(availabilityFailure)
        }
        try {
            val pfd = appContext.contentResolver.openFileDescriptor(Uri.parse(uriString), "r")
                ?: return@withContext IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND,
                        nowMs,
                        "openFileDescriptor returned null for $label"
                    )
                )
            IpcReadResult.Success(
                data = ParcelFileDescriptor.AutoCloseInputStream(pfd),
                health = ProviderHealthStatus(
                    state = ProviderHealthState.CONNECTED,
                    checkedAtMs = nowMs,
                    detail = "Opened read-only $label pipe"
                )
            )
        } catch (e: SecurityException) {
            IpcReadResult.Unavailable(
                ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PERMISSION_DENIED, nowMs, e.message.orEmpty())
            )
        } catch (e: FileNotFoundException) {
            IpcReadResult.Unavailable(
                ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND, nowMs, e.message.orEmpty())
            )
        } catch (e: Exception) {
            IpcReadResult.Unavailable(
                ProviderHealthMapper.fromFailure(
                    ProviderHealthMapper.FailureKind.IO_OR_PARSE_ERROR,
                    nowMs,
                    e.message ?: e.javaClass.simpleName
                )
            )
        }
    }

    private fun checkPackageAndProvider(nowMs: Long): ProviderHealthStatus? {
        val pm = appContext.packageManager
        try {
            pm.getPackageInfo(ScannerIpcContract.SCANNER_PACKAGE, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            return ProviderHealthMapper.fromFailure(
                ProviderHealthMapper.FailureKind.PACKAGE_NOT_INSTALLED,
                nowMs,
                "Package ${ScannerIpcContract.SCANNER_PACKAGE} is not installed"
            )
        }
        val providerInfo = pm.resolveContentProvider(ScannerIpcContract.AUTHORITY, 0)
            ?: return ProviderHealthMapper.fromFailure(
                ProviderHealthMapper.FailureKind.PROVIDER_MISSING,
                nowMs,
                "Authority ${ScannerIpcContract.AUTHORITY} is not exposed"
            )
        if (providerInfo.packageName != ScannerIpcContract.SCANNER_PACKAGE) {
            return ProviderHealthMapper.fromFailure(
                ProviderHealthMapper.FailureKind.PERMISSION_DENIED,
                nowMs,
                "Unexpected provider package: ${providerInfo.packageName}"
            )
        }
        return null
    }

    private suspend fun readUtf8(uriString: String, nowMs: Long): IpcReadResult<String> =
        withContext(Dispatchers.IO) {
            val availabilityFailure = checkPackageAndProvider(nowMs)
            if (availabilityFailure != null) {
                return@withContext IpcReadResult.Unavailable(availabilityFailure)
            }
            try {
                val pfd = appContext.contentResolver.openFileDescriptor(Uri.parse(uriString), "r")
                    ?: return@withContext IpcReadResult.Unavailable(
                        ProviderHealthMapper.fromFailure(
                            ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND,
                            nowMs,
                            "openFileDescriptor returned null for $uriString"
                        )
                    )
                val body = ParcelFileDescriptor.AutoCloseInputStream(pfd).use {
                    it.bufferedReader(Charsets.UTF_8).readText()
                }
                if (body.isBlank()) {
                    return@withContext IpcReadResult.Unavailable(
                        ProviderHealthMapper.fromFailure(
                            ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND,
                            nowMs,
                            "Empty payload returned from $uriString"
                        )
                    )
                }
                IpcReadResult.Success(
                    data = body,
                    health = ProviderHealthStatus(
                        state = ProviderHealthState.CONNECTED,
                        checkedAtMs = nowMs,
                        detail = "Read ${body.length} chars from $uriString"
                    )
                )
            } catch (e: SecurityException) {
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.PERMISSION_DENIED, nowMs, e.message.orEmpty())
                )
            } catch (e: FileNotFoundException) {
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND, nowMs, e.message.orEmpty())
                )
            } catch (e: Exception) {
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.IO_OR_PARSE_ERROR,
                        nowMs,
                        e.message ?: e.javaClass.simpleName
                    )
                )
            }
        }
}
