package com.siam.dmiatrl2.core.chart.indicators

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale

enum class IndicatorKind(val label: String) {
    RAVV("RAVV"),
    TSI("TSI"),
    RIT("RIT")
}

private val COLOR_HEX_REGEX = Regex("^#([0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")

/**
 * Validates `#RRGGBB` or `#AARRGGBB` color hex strings and returns an uppercase
 * normalized string, or [fallback] if malformed.
 */
fun sanitizeColorHex(raw: String, fallback: String): String {
    val trimmed = raw.trim()
    return if (COLOR_HEX_REGEX.matches(trimmed)) trimmed.uppercase(Locale.US) else fallback
}

/**
 * Parses `#RRGGBB` (opaque alpha `FF`) or `#AARRGGBB` to a packed 32-bit ARGB color int.
 * Returns [fallbackArgb] when malformed.
 */
fun parseColorHexToArgb(raw: String, fallbackArgb: Long): Long {
    val clean = raw.trim().removePrefix("#")
    val parsed = when (clean.length) {
        6 -> ("FF$clean").toLongOrNull(16)
        8 -> clean.toLongOrNull(16)
        else -> null
    }
    return parsed ?: fallbackArgb
}

/** Minimal key-value abstraction so [IndicatorSettingsStore] stays JVM-testable without Robolectric. */
interface IndicatorKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class SharedPreferencesIndicatorKeyValueStore(
    private val prefs: SharedPreferences
) : IndicatorKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

@Serializable
data class PersistedIndicatorSettings(
    val version: Int = CURRENT_VERSION,
    val ravv: RavvSettings = RavvSettings(),
    val tsi: TsiSettings = TsiSettings(),
    val rit: RawIntensitySettings = RawIntensitySettings()
) {
    fun validated(): PersistedIndicatorSettings = copy(
        version = CURRENT_VERSION,
        ravv = ravv.validated(),
        tsi = tsi.validated(),
        rit = rit.validated()
    )

    companion object {
        const val CURRENT_VERSION = 1
    }
}

/**
 * Versioned SharedPreferences JSON persistence for chart indicator settings (RAVV, TSI, RIT).
 *
 * Guarantees:
 * - Zero SQLite changes (`dmiatrl2_chart.db` stays at v3).
 * - Strictly decoupled from the V5 telemetry engine and Rule Studio.
 * - `.validated()` applied on both load and save.
 * - Corrupt or unknown-version JSON safely falls back to defaults.
 */
class IndicatorSettingsStore(
    private val kv: IndicatorKeyValueStore
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): PersistedIndicatorSettings {
        val raw = kv.getString(STORAGE_KEY) ?: return PersistedIndicatorSettings()
        return runCatching {
            val decoded = json.decodeFromString(PersistedIndicatorSettings.serializer(), raw)
            decoded.validated()
        }.getOrElse {
            PersistedIndicatorSettings()
        }
    }

    fun save(settings: PersistedIndicatorSettings): PersistedIndicatorSettings {
        val clean = settings.validated()
        val encoded = json.encodeToString(PersistedIndicatorSettings.serializer(), clean)
        kv.putString(STORAGE_KEY, encoded)
        return clean
    }

    fun saveRavv(ravv: RavvSettings): PersistedIndicatorSettings =
        save(load().copy(ravv = ravv.validated()))

    fun saveTsi(tsi: TsiSettings): PersistedIndicatorSettings =
        save(load().copy(tsi = tsi.validated()))

    fun saveRit(rit: RawIntensitySettings): PersistedIndicatorSettings =
        save(load().copy(rit = rit.validated()))

    fun reset(kind: IndicatorKind): PersistedIndicatorSettings {
        val cur = load()
        return save(
            when (kind) {
                IndicatorKind.RAVV -> cur.copy(ravv = RavvSettings(enabled = cur.ravv.enabled))
                IndicatorKind.TSI -> cur.copy(tsi = TsiSettings(enabled = cur.tsi.enabled))
                IndicatorKind.RIT -> cur.copy(rit = RawIntensitySettings(enabled = cur.rit.enabled))
            }
        )
    }

    fun resetAll(): PersistedIndicatorSettings {
        kv.remove(STORAGE_KEY)
        return PersistedIndicatorSettings()
    }

    companion object {
        const val PREFS_NAME = "dmiatrl2_indicator_settings"
        const val STORAGE_KEY = "indicator_settings_v1"

        fun fromContext(context: Context): IndicatorSettingsStore {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return IndicatorSettingsStore(SharedPreferencesIndicatorKeyValueStore(prefs))
        }
    }
}
