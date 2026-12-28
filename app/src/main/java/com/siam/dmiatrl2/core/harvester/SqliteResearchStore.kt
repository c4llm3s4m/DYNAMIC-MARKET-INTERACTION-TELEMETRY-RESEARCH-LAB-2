package com.siam.dmiatrl2.core.harvester

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.siam.dmiatrl2.core.engine.PersistedEngineState
import com.siam.dmiatrl2.core.rules.LegacyRuleMigrationAdapter
import com.siam.dmiatrl2.core.rules.ResearchRuleMetadata
import com.siam.dmiatrl2.core.rules.ResearchRuleRecord
import com.siam.dmiatrl2.core.rules.RuleJsonCodec
import com.siam.dmiatrl2.core.telemetry.ObservationProvenance
import com.siam.dmiatrl2.core.telemetry.TelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * WAL SQLite store for DMIATRL2 canonical rules, immutable rule revisions,
 * recorded observation events/trajectories, forward outcomes, engine hysteresis state,
 * and imported/local ML Harvest snapshots.
 */
class SqliteResearchStore(private val appContext: Context) : SQLiteOpenHelper(
    appContext.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS research_rules (
                id TEXT PRIMARY KEY,
                revision INTEGER NOT NULL,
                enabled INTEGER NOT NULL,
                direction TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                rule_json TEXT NOT NULL,
                rule_json_v1_backup TEXT,
                metadata_json TEXT,
                schema_version INTEGER NOT NULL DEFAULT 3
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS rule_revisions (
                rule_id TEXT NOT NULL,
                revision INTEGER NOT NULL,
                saved_at_ms INTEGER NOT NULL,
                rule_json TEXT NOT NULL,
                PRIMARY KEY (rule_id, revision)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS observation_events (
                event_id TEXT PRIMARY KEY,
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                trigger_ts_ms INTEGER NOT NULL,
                provenance TEXT NOT NULL,
                event_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS imported_snapshots (
                observation_id TEXT PRIMARY KEY,
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                bar_close_ms INTEGER NOT NULL,
                provenance TEXT NOT NULL,
                snapshot_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tracked_outcomes (
                outcome_id TEXT PRIMARY KEY,
                event_id TEXT NOT NULL,
                symbol TEXT NOT NULL,
                timeframe TEXT NOT NULL,
                triggered_at_ms INTEGER NOT NULL,
                status TEXT NOT NULL,
                outcome_json TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS engine_state (
                state_key TEXT PRIMARY KEY,
                saved_at_ms INTEGER NOT NULL,
                state_json TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
        if (oldVersion < 3) {
            migrateRulesV2ToV3(db)
        }
    }

    private fun migrateRulesV2ToV3(db: SQLiteDatabase) {
        val existingCols = HashSet<String>()
        db.rawQuery("PRAGMA table_info(research_rules)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0) existingCols.add(c.getString(nameIdx))
            }
        }
        if ("rule_json_v1_backup" !in existingCols) {
            db.execSQL("ALTER TABLE research_rules ADD COLUMN rule_json_v1_backup TEXT")
        }
        if ("metadata_json" !in existingCols) {
            db.execSQL("ALTER TABLE research_rules ADD COLUMN metadata_json TEXT")
        }
        if ("schema_version" !in existingCols) {
            db.execSQL("ALTER TABLE research_rules ADD COLUMN schema_version INTEGER NOT NULL DEFAULT 2")
        }

        val toMigrate = ArrayList<Triple<String, String, String?>>()
        db.rawQuery(
            "SELECT id, rule_json, rule_json_v1_backup FROM research_rules WHERE schema_version < 3 OR metadata_json IS NULL",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val raw = c.getString(1)
                val backup = if (c.isNull(2)) null else c.getString(2)
                toMigrate.add(Triple(id, raw, backup))
            }
        }
        if (toMigrate.isEmpty()) return

        db.beginTransaction()
        try {
            for ((id, raw, existingBackup) in toMigrate) {
                val res = LegacyRuleMigrationAdapter.migrate(raw)
                val migrated = res.record
                val ruleJson = RuleJsonCodec.encode(migrated.rule)
                val metaJson = RuleJsonCodec.encodeMetadata(migrated.metadata)
                db.update(
                    "research_rules",
                    ContentValues().apply {
                        put("revision", migrated.revision)
                        put("enabled", if (migrated.enabled) 1 else 0)
                        put("direction", migrated.direction.name)
                        put("rule_json", ruleJson)
                        if (existingBackup == null) {
                            put("rule_json_v1_backup", res.originalJson)
                        }
                        put("metadata_json", metaJson)
                        put("schema_version", 3)
                    },
                    "id = ?",
                    arrayOf(id)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun saveRule(record: ResearchRuleRecord): ResearchRuleRecord = withContext(Dispatchers.IO) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        var nextRev = record.revision
        db.rawQuery("SELECT MAX(revision) FROM rule_revisions WHERE rule_id = ?", arrayOf(record.id)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) {
                nextRev = c.getInt(0) + 1
            }
        }
        val persistedMeta = record.metadata.copy(
            revision = nextRev,
            createdAtMs = if (record.metadata.createdAtMs > 0L) record.metadata.createdAtMs else now,
            updatedAtMs = now
        )
        val persisted = record.copy(metadata = persistedMeta)
        val encodedRule = RuleJsonCodec.encode(persisted.rule)
        val encodedMeta = RuleJsonCodec.encodeMetadata(persistedMeta)

        // Preserve any existing rule_json_v1_backup across subsequent saves!
        val existingBackup = db.rawQuery(
            "SELECT rule_json_v1_backup FROM research_rules WHERE id = ?",
            arrayOf(persisted.id)
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }

        db.beginTransaction()
        try {
            db.insertWithOnConflict(
                "research_rules", null,
                ContentValues().apply {
                    put("id", persisted.id)
                    put("revision", persisted.revision)
                    put("enabled", if (persisted.enabled) 1 else 0)
                    put("direction", persisted.direction.name)
                    put("updated_at_ms", persistedMeta.updatedAtMs)
                    put("rule_json", encodedRule)
                    if (existingBackup != null) put("rule_json_v1_backup", existingBackup)
                    put("metadata_json", encodedMeta)
                    put("schema_version", 3)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.insertWithOnConflict(
                "rule_revisions", null,
                ContentValues().apply {
                    put("rule_id", persisted.id)
                    put("revision", persisted.revision)
                    put("saved_at_ms", now)
                    put("rule_json", encodedRule)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        persisted
    }

    suspend fun loadRules(): List<ResearchRuleRecord> = withContext(Dispatchers.IO) {
        val out = ArrayList<ResearchRuleRecord>()
        readableDatabase.rawQuery(
            "SELECT rule_json, metadata_json, revision, enabled, direction, updated_at_ms, schema_version FROM research_rules ORDER BY updated_at_ms DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val ruleJson = c.getString(0)
                val metaJson = if (c.isNull(1)) null else c.getString(1)
                val schemaVer = c.getInt(6)
                if (schemaVer < 3 || metaJson == null) {
                    out.add(LegacyRuleMigrationAdapter.migrate(ruleJson).record)
                } else {
                    val rule = RuleJsonCodec.decode(ruleJson).getOrNull() ?: continue
                    val meta = RuleJsonCodec.decodeMetadata(metaJson).getOrElse {
                        ResearchRuleMetadata(
                            revision = c.getInt(2),
                            updatedAtMs = c.getLong(5)
                        )
                    }
                    out.add(ResearchRuleRecord(rule = rule, metadata = meta))
                }
            }
        }
        out
    }

    /** Returns verbatim legacy v1 rule JSON backup if this rule was migrated from DB v2. */
    suspend fun loadRawRuleBackup(ruleId: String): String? = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT rule_json_v1_backup FROM research_rules WHERE id = ?",
            arrayOf(ruleId)
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }
    }

    /** Updates only `enabled` state without bumping `revision` or polluting `rule_revisions`. */
    suspend fun setRuleEnabled(ruleId: String, enabled: Boolean): ResearchRuleRecord? = withContext(Dispatchers.IO) {
        val db = writableDatabase
        val row = db.rawQuery(
            "SELECT rule_json, metadata_json, rule_json_v1_backup FROM research_rules WHERE id = ?",
            arrayOf(ruleId)
        ).use { c ->
            if (c.moveToFirst()) {
                Triple(
                    c.getString(0),
                    if (c.isNull(1)) null else c.getString(1),
                    if (c.isNull(2)) null else c.getString(2)
                )
            } else null
        } ?: return@withContext null
        val rule = RuleJsonCodec.decode(row.first).getOrNull() ?: return@withContext null
        val meta = row.second?.let { RuleJsonCodec.decodeMetadata(it).getOrNull() } ?: ResearchRuleMetadata()
        val now = System.currentTimeMillis()
        val updatedRule = rule.copy(enabled = enabled)
        val updatedMeta = meta.copy(updatedAtMs = now)
        db.update(
            "research_rules",
            ContentValues().apply {
                put("enabled", if (enabled) 1 else 0)
                put("updated_at_ms", now)
                put("rule_json", RuleJsonCodec.encode(updatedRule))
                put("metadata_json", RuleJsonCodec.encodeMetadata(updatedMeta))
                if (row.third != null) put("rule_json_v1_backup", row.third)
            },
            "id = ?",
            arrayOf(ruleId)
        )
        ResearchRuleRecord(updatedRule, updatedMeta)
    }

    suspend fun deleteRule(id: String) = withContext(Dispatchers.IO) {
        writableDatabase.delete("research_rules", "id = ?", arrayOf(id))
    }

    /**
     * Persists observation events while NEVER overwriting an existing terminal
     * (`COMPLETE` or `INTERRUPTED`) event with a newly generated record for the same `event_id`.
     * Returns the count of skipped conflicts.
     */
    suspend fun upsertEvents(events: List<RecordedObservationEvent>): Int = withContext(Dispatchers.IO) {
        if (events.isEmpty()) return@withContext 0
        val db = writableDatabase
        var skippedConflicts = 0
        db.beginTransaction()
        try {
            for (ev in events) {
                val existingJson = db.rawQuery(
                    "SELECT event_json FROM observation_events WHERE event_id = ?",
                    arrayOf(ev.eventId)
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                if (existingJson != null) {
                    val existing = runCatching {
                        json.decodeFromString(RecordedObservationEvent.serializer(), existingJson)
                    }.getOrNull()
                    if (existing != null &&
                        (existing.recordingStatus == RecordingStatus.COMPLETE ||
                            existing.recordingStatus == RecordingStatus.INTERRUPTED) &&
                        ev.recordingStatus == RecordingStatus.COLLECTING
                    ) {
                        skippedConflicts++
                        continue
                    }
                    if (existing != null &&
                        existing.recordingStatus == RecordingStatus.COMPLETE &&
                        existing.points.size > ev.points.size
                    ) {
                        skippedConflicts++
                        continue
                    }
                }
                db.insertWithOnConflict(
                    "observation_events", null,
                    ContentValues().apply {
                        put("event_id", ev.eventId)
                        put("symbol", ev.symbol)
                        put("timeframe", ev.timeframe.apiValue)
                        put("trigger_ts_ms", ev.triggerTimestampMs)
                        put("provenance", ev.provenance.name)
                        put("event_json", json.encodeToString(RecordedObservationEvent.serializer(), ev))
                    },
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        skippedConflicts
    }

    suspend fun loadEvents(limit: Int = 200): List<RecordedObservationEvent> = withContext(Dispatchers.IO) {
        val out = ArrayList<RecordedObservationEvent>()
        readableDatabase.rawQuery(
            "SELECT event_json FROM observation_events ORDER BY trigger_ts_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString())
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(RecordedObservationEvent.serializer(), c.getString(0))
                }.getOrNull()?.let(out::add)
            }
        }
        out
    }

    /**
     * Persists tracked outcomes while NEVER overwriting an existing terminal
     * (`RESOLVED`, `INTERRUPTED`, `INCOMPLETE`) outcome with a fresh `PENDING` record.
     * Returns the count of skipped conflicts.
     */
    suspend fun upsertOutcomes(outcomes: List<TrackedOutcome>): Int = withContext(Dispatchers.IO) {
        if (outcomes.isEmpty()) return@withContext 0
        val db = writableDatabase
        var skippedConflicts = 0
        db.beginTransaction()
        try {
            for (o in outcomes) {
                val existingStatus = db.rawQuery(
                    "SELECT status FROM tracked_outcomes WHERE outcome_id = ?",
                    arrayOf(o.outcomeId)
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                val isExistingTerminal = existingStatus == OutcomeStatus.RESOLVED.name ||
                    existingStatus == OutcomeStatus.INTERRUPTED.name ||
                    existingStatus == OutcomeStatus.INCOMPLETE.name
                if (isExistingTerminal && o.status == OutcomeStatus.PENDING) {
                    skippedConflicts++
                    continue
                }
                db.insertWithOnConflict(
                    "tracked_outcomes", null,
                    ContentValues().apply {
                        put("outcome_id", o.outcomeId)
                        put("event_id", o.eventId)
                        put("symbol", o.symbol)
                        put("timeframe", o.timeframe.apiValue)
                        put("triggered_at_ms", o.triggeredAtMs)
                        put("status", o.status.name)
                        put("outcome_json", json.encodeToString(TrackedOutcome.serializer(), o))
                    },
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        skippedConflicts
    }

    suspend fun loadOutcomes(limit: Int = 200): List<TrackedOutcome> = withContext(Dispatchers.IO) {
        val out = ArrayList<TrackedOutcome>()
        readableDatabase.rawQuery(
            "SELECT outcome_json FROM tracked_outcomes ORDER BY triggered_at_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString())
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(TrackedOutcome.serializer(), c.getString(0))
                }.getOrNull()?.let(out::add)
            }
        }
        out
    }

    /** Preserves original `capturedAtMs` and provenance via `CONFLICT_IGNORE` on `observation_id`. */
    suspend fun upsertSnapshot(snapshot: TelemetrySnapshot) = withContext(Dispatchers.IO) {
        writableDatabase.insertWithOnConflict(
            "imported_snapshots", null,
            ContentValues().apply {
                put("observation_id", snapshot.observationId)
                put("symbol", snapshot.symbol)
                put("timeframe", snapshot.timeframe)
                put("bar_close_ms", snapshot.barCloseTimeMs)
                put("provenance", snapshot.provenance.name)
                put("snapshot_json", json.encodeToString(TelemetrySnapshot.serializer(), snapshot))
            },
            SQLiteDatabase.CONFLICT_IGNORE
        )
    }

    suspend fun loadSnapshots(limit: Int = 200): List<TelemetrySnapshot> = withContext(Dispatchers.IO) {
        val out = ArrayList<TelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT snapshot_json FROM imported_snapshots ORDER BY bar_close_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 1000).toString())
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(0))
                }.getOrNull()?.let(out::add)
            }
        }
        out
    }

    /** True total row count inside `imported_snapshots` (never capped at UI preview slice). */
    suspend fun countSnapshots(): Int = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM imported_snapshots", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /**
     * Loads ALL matching snapshots for Replay Harvest with optional SQL symbol/timeframe pre-filtering
     * (fixes the 200-row UI slice cap observed on large 9,000+ row archives).
     */
    suspend fun loadAllSnapshotsForReplay(
        symbol: String? = null,
        timeframe: String? = null,
        maxRows: Int = 50_000
    ): List<TelemetrySnapshot> = withContext(Dispatchers.IO) {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        val symClean = symbol?.trim()?.takeIf { it.isNotEmpty() }
        val tfClean = timeframe?.trim()?.takeIf { it.isNotEmpty() }
        if (symClean != null) {
            clauses.add("UPPER(symbol) = UPPER(?)")
            args.add(symClean)
        }
        if (tfClean != null) {
            clauses.add("LOWER(timeframe) = LOWER(?)")
            args.add(tfClean)
        }
        val where = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
        args.add(maxRows.coerceAtLeast(1).toString())
        val out = ArrayList<TelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT snapshot_json FROM imported_snapshots $where ORDER BY bar_close_ms DESC LIMIT ?",
            args.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(0))
                }.getOrNull()?.let(out::add)
            }
        }
        out
    }

    /**
     * Streams EVERY row in `imported_snapshots` in bounded pages (zero 200-row cap, bounded RAM)
     * for full ML Harvest CSV exports.
     */
    fun streamAllSnapshots(batchSize: Int = 500, consumer: (TelemetrySnapshot) -> Unit): Int {
        val safeBatch = batchSize.coerceIn(50, 2_000)
        var offset = 0
        var processed = 0
        val db = readableDatabase
        while (true) {
            var batchRows = 0
            db.rawQuery(
                "SELECT snapshot_json FROM imported_snapshots ORDER BY bar_close_ms DESC, observation_id ASC LIMIT ? OFFSET ?",
                arrayOf(safeBatch.toString(), offset.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    batchRows++
                    val snap = runCatching {
                        json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(0))
                    }.getOrNull() ?: continue
                    consumer(snap)
                    processed++
                }
            }
            if (batchRows < safeBatch) break
            offset += batchRows
        }
        return processed
    }

    /**
     * Loads up to [maxPerSeries] most recent closed snapshots per `(symbol, timeframe)`
     * ordered oldest → newest to hydrate [com.siam.dmiatrl2.core.rules.SnapshotLookbackBuffer]
     * on startup without loading full historical archives into RAM.
     */
    suspend fun loadRecentSnapshotsBySeries(
        maxPerSeries: Int = 20,
        maxTotalScan: Int = 15_000
    ): List<TelemetrySnapshot> = withContext(Dispatchers.IO) {
        val safePerSeries = maxPerSeries.coerceIn(1, 50)
        val countsBySeries = HashMap<String, Int>()
        val selected = ArrayList<TelemetrySnapshot>()
        readableDatabase.rawQuery(
            "SELECT symbol, timeframe, snapshot_json FROM imported_snapshots WHERE bar_close_ms > 0 ORDER BY bar_close_ms DESC LIMIT ?",
            arrayOf(maxTotalScan.coerceAtLeast(1).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val key = "${c.getString(0).trim().uppercase()}|${c.getString(1).trim().lowercase()}"
                val seen = countsBySeries[key] ?: 0
                if (seen >= safePerSeries) continue
                val snap = runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(2))
                }.getOrNull() ?: continue
                countsBySeries[key] = seen + 1
                selected.add(snap)
            }
        }
        selected.sortWith(compareBy<TelemetrySnapshot>({ it.barCloseTimeMs }, { it.capturedAtMs }))
        selected
    }

    /**
     * Loads up to [limit] deduplicated closed snapshots strictly BEFORE [beforeBarCloseMs]
     * for `(symbol, timeframe)`, ordered chronologically oldest → newest.
     * Prefers `DMIATRL2_LOCAL_ENGINE` when multiple provenances share a bar close.
     */
    suspend fun loadPriorSnapshotsBefore(
        symbol: String,
        timeframe: String,
        beforeBarCloseMs: Long,
        limit: Int
    ): List<TelemetrySnapshot> = withContext(Dispatchers.IO) {
        if (beforeBarCloseMs <= 0L || limit <= 0) return@withContext emptyList()
        val safeLimit = limit.coerceIn(1, 50)
        val byClose = LinkedHashMap<Long, TelemetrySnapshot>()
        readableDatabase.rawQuery(
            """
            SELECT bar_close_ms, snapshot_json FROM imported_snapshots
            WHERE UPPER(symbol) = UPPER(?) AND LOWER(timeframe) = LOWER(?)
              AND bar_close_ms > 0 AND bar_close_ms < ?
            ORDER BY bar_close_ms DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(symbol.trim(), timeframe.trim(), beforeBarCloseMs.toString(), (safeLimit * 3).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val closeMs = c.getLong(0)
                val snap = runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(1))
                }.getOrNull() ?: continue
                val existing = byClose[closeMs]
                if (existing == null || provenanceRank(snap.provenance) < provenanceRank(existing.provenance)) {
                    byClose[closeMs] = snap
                }
            }
        }
        byClose.values
            .sortedByDescending { it.barCloseTimeMs }
            .take(safeLimit)
            .sortedBy { it.barCloseTimeMs }
    }

    /**
     * Loads up to [limit] deduplicated closed snapshots strictly AFTER [afterBarCloseMs]
     * for `(symbol, timeframe)`, ordered chronologically oldest → newest.
     * Prefers `DMIATRL2_LOCAL_ENGINE` when multiple provenances share a bar close.
     */
    suspend fun loadSnapshotsAfter(
        symbol: String,
        timeframe: String,
        afterBarCloseMs: Long,
        limit: Int
    ): List<TelemetrySnapshot> = withContext(Dispatchers.IO) {
        if (afterBarCloseMs <= 0L || limit <= 0) return@withContext emptyList()
        val safeLimit = limit.coerceIn(1, 50)
        val byClose = LinkedHashMap<Long, TelemetrySnapshot>()
        readableDatabase.rawQuery(
            """
            SELECT bar_close_ms, snapshot_json FROM imported_snapshots
            WHERE UPPER(symbol) = UPPER(?) AND LOWER(timeframe) = LOWER(?)
              AND bar_close_ms > ?
            ORDER BY bar_close_ms ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(symbol.trim(), timeframe.trim(), afterBarCloseMs.toString(), (safeLimit * 3).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val closeMs = c.getLong(0)
                val snap = runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(1))
                }.getOrNull() ?: continue
                val existing = byClose[closeMs]
                if (existing == null || provenanceRank(snap.provenance) < provenanceRank(existing.provenance)) {
                    byClose[closeMs] = snap
                }
            }
        }
        byClose.values
            .sortedBy { it.barCloseTimeMs }
            .take(safeLimit)
    }

    private fun provenanceRank(prov: ObservationProvenance): Int = when (prov) {
        ObservationProvenance.DMIATRL2_LOCAL_ENGINE -> 0
        ObservationProvenance.SCANNER_IMPORTED_ARCHIVE -> 1
        ObservationProvenance.SCANNER_IPC_LIVE -> 2
        ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED -> 3
        ObservationProvenance.DMIATRL2_CHART_ONLY -> 4
    }

    /**
     * Looks up an exact persisted snapshot for `(symbol, timeframe, barCloseMs)` within
     * [toleranceMs], preferring `DMIATRL2_LOCAL_ENGINE` over reconstructed or archive rows.
     */
    suspend fun findSnapshotForBar(
        symbol: String,
        timeframe: String,
        barCloseMs: Long,
        toleranceMs: Long = 1_000L
    ): TelemetrySnapshot? = withContext(Dispatchers.IO) {
        if (barCloseMs <= 0L) return@withContext null
        val lo = (barCloseMs - toleranceMs).coerceAtLeast(0L)
        val hi = barCloseMs + toleranceMs
        val candidates = ArrayList<TelemetrySnapshot>()
        readableDatabase.rawQuery(
            """
            SELECT snapshot_json FROM imported_snapshots
            WHERE UPPER(symbol) = UPPER(?) AND LOWER(timeframe) = LOWER(?)
              AND bar_close_ms BETWEEN ? AND ?
            """.trimIndent(),
            arrayOf(symbol.trim(), timeframe.trim(), lo.toString(), hi.toString())
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    json.decodeFromString(TelemetrySnapshot.serializer(), c.getString(0))
                }.getOrNull()?.let(candidates::add)
            }
        }
        candidates.minByOrNull { snap ->
            when (snap.provenance) {
                ObservationProvenance.DMIATRL2_LOCAL_ENGINE -> 0
                ObservationProvenance.SCANNER_IMPORTED_ARCHIVE -> 1
                ObservationProvenance.SCANNER_IPC_LIVE -> 2
                ObservationProvenance.DMIATRL2_HISTORICAL_RECONSTRUCTED -> 3
                ObservationProvenance.DMIATRL2_CHART_ONLY -> 4
            }
        }
    }

    suspend fun saveEngineState(state: PersistedEngineState) = withContext(Dispatchers.IO) {
        writableDatabase.insertWithOnConflict(
            "engine_state", null,
            ContentValues().apply {
                put("state_key", KEY_V5_ENGINE)
                put("saved_at_ms", state.savedAtMs)
                put("state_json", json.encodeToString(PersistedEngineState.serializer(), state))
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    suspend fun loadEngineState(): PersistedEngineState? = withContext(Dispatchers.IO) {
        readableDatabase.rawQuery(
            "SELECT state_json FROM engine_state WHERE state_key = ?",
            arrayOf(KEY_V5_ENGINE)
        ).use { c ->
            if (c.moveToFirst()) {
                runCatching {
                    json.decodeFromString(PersistedEngineState.serializer(), c.getString(0))
                }.getOrNull()
            } else null
        }
    }

    /** Deletes events, outcomes, and snapshots strictly older than [cutoffMs]. Never deletes saved rules. */
    suspend fun pruneOlderThan(cutoffMs: Long): Int = withContext(Dispatchers.IO) {
        val db = writableDatabase
        var removed = 0
        db.beginTransaction()
        try {
            removed += db.delete("observation_events", "trigger_ts_ms < ?", arrayOf(cutoffMs.toString()))
            removed += db.delete("tracked_outcomes", "triggered_at_ms < ?", arrayOf(cutoffMs.toString()))
            removed += db.delete("imported_snapshots", "bar_close_ms < ?", arrayOf(cutoffMs.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        removed
    }

    /**
     * Startup recovery: marks leftover `COLLECTING` trajectories from a prior process kill
     * as `INTERRUPTED` without altering existing `PRE`/`TRIGGER` points.
     * `PENDING` outcomes intentionally stay `PENDING` so forward tracking resumes across restarts.
     */
    suspend fun recoverInterruptedSessions(): Int = withContext(Dispatchers.IO) {
        val allEvents = loadEvents(limit = 500)
        val recoveredEvents = StartupRecoveryHelper.recoverInterruptedEvents(allEvents)
        if (recoveredEvents.isNotEmpty()) {
            upsertEvents(recoveredEvents)
        }
        recoveredEvents.size
    }

    fun dbSizeBytes(): Long {
        val f = appContext.getDatabasePath(DB_NAME)
        return if (f.exists()) f.length() else 0L
    }

    companion object {
        const val DB_NAME = "dmiatrl2_research.db"
        const val DB_VERSION = 3
        private const val KEY_V5_ENGINE = "v5_engine_state"
    }
}
