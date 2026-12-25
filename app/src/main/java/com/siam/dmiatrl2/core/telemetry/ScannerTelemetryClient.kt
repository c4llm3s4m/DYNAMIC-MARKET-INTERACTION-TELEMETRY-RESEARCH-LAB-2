package com.siam.dmiatrl2.core.telemetry

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.InputStream

/**
 * Typed client contract wrapping PerpRadarScanner's read-only [TelemetryProvider] IPC.
 *
 * NOTE: As of the verified Scanner baseline, PerpRadarScanner exposes `/rules`, `/outcomes`,
 * and `/trajectories` (plus out-of-scope PaperBot routes). Live per-symbol snapshot, `/events`,
 * `/ml_harvest`, and `/health` routes are documented as required Scanner additions in
 * `docs/scanner_ipc_contract.md`.
 */
interface ScannerTelemetryClient {
    suspend fun checkHealth(nowMs: Long = System.currentTimeMillis()): ProviderHealthStatus
    suspend fun fetchRulesJson(nowMs: Long = System.currentTimeMillis()): IpcReadResult<String>
    suspend fun fetchOutcomesCsv(nowMs: Long = System.currentTimeMillis()): IpcReadResult<String>
    suspend fun openTrajectoriesStream(nowMs: Long = System.currentTimeMillis()): IpcReadResult<InputStream>
}

/**
 * Read-only Android [ContentResolver] implementation using `openFileDescriptor(uri, "r")`.
 * Strictly maps installation, signature-permission, missing-data, and IO errors into
 * [ProviderHealthState] without fabricating telemetry.
 */
class AndroidScannerTelemetryClient(
    context: Context,
    private val staleThresholdMs: Long = ScannerIpcContract.DEFAULT_STALE_THRESHOLD_MS
) : ScannerTelemetryClient {

    private val appContext = context.applicationContext

    override suspend fun checkHealth(nowMs: Long): ProviderHealthStatus = withContext(Dispatchers.IO) {
        val availabilityFailure = checkPackageAndProvider(nowMs)
        if (availabilityFailure != null) return@withContext availabilityFailure
        when (val rulesResult = readUtf8(ScannerIpcContract.URI_RULES, nowMs)) {
            is IpcReadResult.Success -> ProviderHealthMapper.fromPayload(
                recordCount = if (rulesResult.data.trim().let { it.isEmpty() || it == "[]" }) 0 else 1,
                latestTimestampMs = null,
                checkedAtMs = nowMs,
                staleThresholdMs = staleThresholdMs
            )
            is IpcReadResult.Unavailable -> rulesResult.health
        }
    }

    override suspend fun fetchRulesJson(nowMs: Long): IpcReadResult<String> =
        readUtf8(ScannerIpcContract.URI_RULES, nowMs)

    override suspend fun fetchOutcomesCsv(nowMs: Long): IpcReadResult<String> =
        readUtf8(ScannerIpcContract.URI_OUTCOMES, nowMs)

    override suspend fun openTrajectoriesStream(nowMs: Long): IpcReadResult<InputStream> =
        withContext(Dispatchers.IO) {
            val availabilityFailure = checkPackageAndProvider(nowMs)
            if (availabilityFailure != null) {
                return@withContext IpcReadResult.Unavailable(availabilityFailure)
            }
            try {
                val pfd = appContext.contentResolver.openFileDescriptor(
                    Uri.parse(ScannerIpcContract.URI_TRAJECTORIES),
                    "r"
                ) ?: return@withContext IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND,
                        nowMs,
                        "openFileDescriptor returned null for /trajectories"
                    )
                )
                val stream = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                IpcReadResult.Success(
                    data = stream,
                    health = ProviderHealthStatus(
                        state = ProviderHealthState.CONNECTED,
                        checkedAtMs = nowMs,
                        detail = "Opened read-only /trajectories pipe"
                    )
                )
            } catch (e: SecurityException) {
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.PERMISSION_DENIED,
                        nowMs,
                        e.message.orEmpty()
                    )
                )
            } catch (e: FileNotFoundException) {
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND,
                        nowMs,
                        e.message.orEmpty()
                    )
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
                val body = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use {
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
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.PERMISSION_DENIED,
                        nowMs,
                        e.message.orEmpty()
                    )
                )
            } catch (e: FileNotFoundException) {
                IpcReadResult.Unavailable(
                    ProviderHealthMapper.fromFailure(
                        ProviderHealthMapper.FailureKind.EMPTY_OR_NOT_FOUND,
                        nowMs,
                        e.message.orEmpty()
                    )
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
