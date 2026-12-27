package com.siam.dmiatrl2.core.harvester

import com.siam.dmiatrl2.core.chart.ChartTimeframe
import com.siam.dmiatrl2.core.rules.RuleDirection
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetryAvailability
import kotlinx.serialization.Serializable

@Serializable
enum class TrajectoryRole(val label: String) {
    PRE("PRE"),
    TRIGGER("TRIGGER"),
    POST("POST")
}

@Serializable
enum class RecordingStatus(val label: String) {
    COLLECTING("COLLECTING"),
    COMPLETE("COMPLETE"),
    INTERRUPTED("INTERRUPTED"),
    INCOMPLETE("INCOMPLETE")
}

@Serializable
enum class OutcomeStatus(val label: String) {
    PENDING("PENDING"),
    RESOLVED("RESOLVED"),
    INTERRUPTED("INTERRUPTED"),
    INCOMPLETE("INCOMPLETE")
}

/**
 * Scanner-parity CSV export formats matching PerpRadarScanner's `RuleEventRecorder.kt`
 * (33-col outcomes summary, 140-col single-outcome trajectory, 147-col bulk trajectories).
 */
@Serializable
enum class AllowedExportType(val label: String) {
    OUTCOMES_SUMMARY_CSV("Export Outcomes CSV"),
    SINGLE_OUTCOME_TRAJECTORY_CSV("Export Single CSV"),
    BULK_TRAJECTORIES_CSV("Export Bulk Trajectories CSV")
}

/**
 * Bounded per-session recording limits preventing unbounded memory/storage growth.
 */
@Serializable
data class BoundedRecordingConfig(
    val preTriggerPoints: Int = 5,
    val postTriggerPoints: Int = 5,
    val samplingIntervalMs: Long = 15_000L,
    val cooldownScans: Int = 3,
    val maxConcurrentSessions: Int = 64,
    val maxRamBufferPoints: Int = 30,
    val retentionDays: Int = 30,
    val minFreeSpaceMb: Long = 500L
)

@Serializable
data class TrajectoryPoint(
    val stepOffset: Int,
    val role: TrajectoryRole,
    val timestampMs: Long,
    val barOpenTimeMs: Long,
    val isClosed: Boolean,
    val price: Double?,
    val provenance: ObservationProvenance,
    val availability: TelemetryAvailability,
    val numericValues: Map<String, Double> = emptyMap(),
    val enumValues: Map<String, String> = emptyMap(),
    val booleanValues: Map<String, Boolean> = emptyMap(),
    val missingFields: List<String> = emptyList()
)

@Serializable
data class RecordedObservationEvent(
    val eventId: String,
    val ruleId: String? = null,
    val ruleRevision: Int? = null,
    val ruleName: String? = null,
    val direction: RuleDirection? = null,
    val symbol: String,
    val timeframe: ChartTimeframe,
    val triggerTimestampMs: Long,
    val capturedAtMs: Long,
    val provenance: ObservationProvenance,
    val availability: TelemetryAvailability,
    val recordingStatus: RecordingStatus,
    val targetPrePoints: Int = 0,
    val targetPostPoints: Int = 0,
    val samplingIntervalMs: Long = 0L,
    val outcomeHorizonMinutes: Int = 0,
    val points: List<TrajectoryPoint> = emptyList(),
    val missingFields: List<String> = emptyList(),
    /** Stored as String so historical event rows (`"EXACT"` / `"SIMILARITY"`) deserialize safely. */
    val matchMode: String? = null,
    val matchPct: Double? = null,
    val matchedConditions: List<String> = emptyList(),
    val failedConditions: List<String> = emptyList(),
    val missingConditionFields: List<String> = emptyList()
)

@Serializable
data class TrackedOutcome(
    val outcomeId: String,
    val eventId: String,
    val ruleId: String,
    val ruleRevision: Int,
    val ruleName: String? = null,
    val direction: RuleDirection,
    val symbol: String,
    val timeframe: ChartTimeframe,
    val status: OutcomeStatus,
    val triggeredAtMs: Long,
    val expiresAtMs: Long,
    val resolvedAtMs: Long? = null,
    val entryPrice: Double,
    val currentPrice: Double,
    val exitPrice: Double? = null,
    val rawReturnPct: Double? = null,
    val directionalReturnPct: Double? = null,
    val mfePct: Double? = null,
    val maePct: Double? = null,
    val mfeAtMs: Long? = null,
    val maeAtMs: Long? = null,
    val minutesToMfe: Double? = null,
    val minutesToMae: Double? = null,
    val missingFields: List<String> = emptyList(),
    val gapDetected: Boolean = false,
    val coverageNote: String? = null,
    val incompleteReason: String? = null,
    val lastObservedAtMs: Long? = null
)
