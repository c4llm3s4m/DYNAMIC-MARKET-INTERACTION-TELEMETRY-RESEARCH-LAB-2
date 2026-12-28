package com.siam.dmiatrl2.core.harvester

import android.content.Context
import android.content.SharedPreferences
import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.market.ScanScopeMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

/** Minimal key-value abstraction so [ScannerPreferencesStore] stays JVM-testable without Robolectric. */
interface ScannerKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class SharedPreferencesScannerKeyValueStore(
    private val prefs: SharedPreferences
) : ScannerKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

@Serializable
data class PersistedScannerPreferences(
    val version: Int = CURRENT_VERSION,
    val scopeMode: String = ScanScopeMode.CUSTOM_WATCHLIST.name,
    val topN: Int = SchedulerState.DEFAULT_TOP_N,
    val customWatchlist: List<String> = SchedulerState.DEFAULT_WATCHLIST,
    val selectedTimeframes: List<String> = listOf(ChartTimeframe.M5.apiValue, ChartTimeframe.M15.apiValue),
    val recordingConfig: BoundedRecordingConfig = BoundedRecordingConfig()
) {
    fun resolvedScopeMode(): ScanScopeMode =
        ScanScopeMode.entries.firstOrNull { it.name.equals(scopeMode.trim(), ignoreCase = true) }
            ?: ScanScopeMode.CUSTOM_WATCHLIST

    fun resolvedTimeframes(): List<ChartTimeframe> {
        val parsed = selectedTimeframes
            .mapNotNull { raw ->
                val clean = raw.trim()
                ChartTimeframe.entries.firstOrNull {
                    it.apiValue.equals(clean, ignoreCase = true) || it.name.equals(clean, ignoreCase = true)
                }
            }
            .distinct()
            .sortedBy { it.durationMs }
        return if (parsed.isEmpty()) listOf(ChartTimeframe.M5, ChartTimeframe.M15) else parsed
    }

    fun validated(): PersistedScannerPreferences {
        val cleanScope = resolvedScopeMode().name
        val cleanTopN = topN.coerceIn(1, MAX_TOP_N)
        val cleanWatchlist = customWatchlist
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { SchedulerState.DEFAULT_WATCHLIST }
        val cleanTfs = resolvedTimeframes().map { it.apiValue }
        val cleanCfg = recordingConfig.copy(
            preTriggerPoints = recordingConfig.preTriggerPoints.coerceIn(0, 30),
            postTriggerPoints = recordingConfig.postTriggerPoints.coerceIn(0, 30),
            samplingIntervalMs = recordingConfig.samplingIntervalMs.coerceAtLeast(0L),
            cooldownScans = recordingConfig.cooldownScans.coerceAtLeast(0),
            maxConcurrentSessions = recordingConfig.maxConcurrentSessions.coerceIn(1, 500),
            maxRamBufferPoints = recordingConfig.maxRamBufferPoints.coerceIn(1, 200),
            retentionDays = recordingConfig.retentionDays.coerceAtLeast(1),
            minFreeSpaceMb = recordingConfig.minFreeSpaceMb.coerceAtLeast(50L)
        )
        return copy(
            version = CURRENT_VERSION,
            scopeMode = cleanScope,
            topN = cleanTopN,
            customWatchlist = cleanWatchlist,
            selectedTimeframes = cleanTfs,
            recordingConfig = cleanCfg
        )
    }

    companion object {
        const val CURRENT_VERSION = 1
        const val MAX_TOP_N = 1_000
    }
}

/**
 * SharedPreferences JSON persistence for Local Scanner configuration (`scopeMode`, `topN`,
 * `customWatchlist`, `selectedTimeframes`, and `recordingConfig`).
 *
 * Zero SQLite schema changes; corrupt JSON or invalid values safely fall back to defaults.
 */
class ScannerPreferencesStore(
    private val kv: ScannerKeyValueStore
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun hasSavedConfig(): Boolean = kv.getString(STORAGE_KEY) != null

    fun load(): PersistedScannerPreferences {
        val raw = kv.getString(STORAGE_KEY) ?: return PersistedScannerPreferences()
        return runCatching {
            json.decodeFromString(PersistedScannerPreferences.serializer(), raw).validated()
        }.getOrElse {
            PersistedScannerPreferences()
        }
    }

    fun save(prefs: PersistedScannerPreferences): PersistedScannerPreferences {
        val clean = prefs.validated()
        val encoded = json.encodeToString(PersistedScannerPreferences.serializer(), clean)
        kv.putString(STORAGE_KEY, encoded)
        return clean
    }

    fun update(transform: (PersistedScannerPreferences) -> PersistedScannerPreferences): PersistedScannerPreferences =
        save(transform(load()))

    fun reset(): PersistedScannerPreferences {
        kv.remove(STORAGE_KEY)
        return PersistedScannerPreferences()
    }

    companion object {
        const val PREFS_NAME = "dmiatrl2_scanner_preferences"
        const val STORAGE_KEY = "scanner_prefs_v1"

        fun fromContext(context: Context): ScannerPreferencesStore {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return ScannerPreferencesStore(SharedPreferencesScannerKeyValueStore(prefs))
        }
    }
}
