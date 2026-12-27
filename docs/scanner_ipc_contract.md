# PerpRadarScanner `TelemetryProvider` IPC Contract (RETIRED — Historical Reference)

> **STATUS: RETIRED AS OF STAGE 4 (ML Harvest importer/writer also removed in Batch A)**
> DMIATRL2 is a **100% standalone** Android research workbench powered by its own ported pure-Kotlin V5 engine pipeline (`core.engine`), `LocalMarketScheduler`, and `LocalRuleEventRecorder`.
> - `com.siam.perpradarscanner.permission.READ_TELEMETRY` and `<queries>` entries were removed from `app/src/main/AndroidManifest.xml`.
> - All live IPC clients/DTOs (`ScannerIpcContract.kt`, `ScannerTelemetryClient.kt`, `ScannerIpcDtos.kt`, `ProviderHealthMapper.kt`) were removed.
> - `LocalMlHarvestStore`, `StreamingMlHarvestImporter`, and `MlHarvestArchiveImporter` were removed in Batch A (`CsvLineParser.kt` retains the standalone RFC-4180 CSV line tokenizer). Existing `SCANNER_IMPORTED_ARCHIVE` / `SCANNER_IPC_LIVE` enum values remain solely for backward-compatible deserialization of historical SQLite rows.
>
> **Original read-only contract (preserved for historical reference):**
> - `app/src/main/java/com/siam/perpradarscanner/telemetry/TelemetryProvider.kt`
> - `app/src/main/java/com/siam/perpradarscanner/telemetry/TelemetryIpcModels.kt`
> - `app/src/main/AndroidManifest.xml`
> - `app/src/main/java/com/siam/perpradarscanner/data/rule/RuleEventRecorder.kt`
> - `app/src/main/java/com/siam/perpradarscanner/data/rule/TelemetryCatalog.kt`
> - `app/src/main/java/com/siam/perpradarscanner/data/ml/MlHarvestCsvSchema.kt`
>
> PerpRadarScanner was **NOT** modified from DMIATRL2.

---

## 1. Provider Identity & Access Requirements

| Attribute | Verified Value |
|---|---|
| Host Package | `com.siam.perpradarscanner` |
| Provider Class | `com.siam.perpradarscanner.telemetry.TelemetryProvider` |
| Authority | `com.siam.perpradarscanner.telemetry` |
| Exported | `true` |
| Read Permission | `com.siam.perpradarscanner.permission.READ_TELEMETRY` (`signature`) |
| Transport | `ContentResolver.openFileDescriptor(uri, "r")` → pipe `ParcelFileDescriptor` |
| Supported Modes | `"r"` only (any other mode throws `SecurityException`) |
| `query()` | Always returns `null` |
| `insert()` / `update()` / `delete()` | Throw `UnsupportedOperationException("TelemetryProvider is read-only")` |

### Optional Query Parameters
Supported on `/snapshot`, `/events`, `/outcomes`, `/trajectories`, and `/ml_harvest`:

| Parameter | Behavior |
|---|---|
| `symbol` | Trimmed, case-insensitive exact match |
| `timeframe` | **Strict case-insensitive equality** — never clamps `"1m"` → `"5m"` |
| `sinceMs` | Filters `barCloseTimeMs ?: capturedAtMs` (`/snapshot`), `triggeredAtMs` (`/events`, `/outcomes`, `/trajectories`), `barCloseTimeMs` (`/ml_harvest`) |
| `limit` | Positive `Int`; invalid or `<= 0` ignored |

When omitted, all routes preserve full-read backward-compatible behavior.

---

## 2. Implemented Routes

| URI | MIME Type | Payload / DTO | DMIATRL2 Status |
|---|---|---|---|
| `content://com.siam.perpradarscanner.telemetry/health` | `application/json` | `TelemetryHealthDto` | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/snapshot` | `application/json` | `TelemetrySnapshotResponseDto` | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/events` | `application/json` | `TelemetryEventsResponseDto` | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/ml_harvest` | `text/csv` (streamed) | ML Harvest v4 CSV (header + rows) | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/rules` | `application/json` | `TelemetryRule[]` | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/outcomes` | `text/csv` | `scanner_outcomes_v2` CSV | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/trajectories` | `text/csv` (streamed) | `scanner_outcome_trajectory_v2` CSV | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/bot_trades` | `text/csv` | PaperBot closed positions | **EXCLUDED** |
| `content://com.siam.perpradarscanner.telemetry/bot_archive` | `application/json` | PaperBot archive JSON | **EXCLUDED** |

---

## 3. New Route DTO Schemas (Exact Match to `TelemetryIpcModels.kt`)

### 3.1 `/health` → `TelemetryHealthDto`
- `appVersion: String`
- `generatedAtMs: Long`
- `isScanning: Boolean`
- `lastScanCompletedAtMs: Long`
- `lastCompletedScanLagMs: Long?`
- `activeTimeframes: List<String>`
- `universeSymbolCount: Int`
- `snapshotRowCount: Int`
- `mlHarvestSchemaVersion: Int` (`4`)
- `mlHarvestHeaderFingerprint: String`
- `mlHarvestEnabled: Boolean`
- `mlHarvestActiveUtcDate: String`
- `wsState: String`
- `runtimeAvailable: Boolean`

### 3.2 `/snapshot` → `TelemetrySnapshotResponseDto`
- `generatedAtMs: Long`, `schemaVersion: Int` (`4`), `query: TelemetryQueryEchoDto`, `count: Int`, `rows: List<TelemetrySnapshotRowDto>`
- Each `TelemetrySnapshotRowDto` preserves:
  - Timing & freshness: `symbol`, `timeframe`, `barOpenTimeMs: Long?` (strictly closed or null), `barCloseTimeMs: Long?` (strictly closed or null), `activeBarOpenTimeMs: Long?`, `activeBarCloseTimeMs: Long?`, `capturedAtMs`, `captureLagMs: Long?`, `ageMs`, `isStale`, `hasClosedBar`, `latestClosedIsLastCandle`, `klineCount`, `isWarmupComplete`.
  - Rule-compatible numeric/enum/boolean fields (non-finite sanitized to `null`).

### 3.3 `/events` → `TelemetryEventsResponseDto`
- `generatedAtMs: Long`, `query: TelemetryQueryEchoDto`, `count: Int`, `events: List<RecordedRuleEvent>`

### 3.4 `/ml_harvest` (`text/csv`, streamed pipe)
- ML Harvest schema `v4` (`187` columns) with header row intact. DMIATRL2 parses strictly by header name via `StreamingMlHarvestImporter`.

---

## 4. Provenance & Non-Fabrication Rules in DMIATRL2

| Condition | Assigned Provenance |
|---|---|
| Chart `Capture Now` with fresh `/snapshot` row matching exact `(symbol, timeframe, barOpen/Close)` | `SCANNER_IPC_LIVE` |
| Chart `Capture Now` for historical candle, stale `/snapshot`, mismatched timeframe, or unavailable IPC | `DMIATRL2_CHART_ONLY` |
| ML Harvest `.csv` / `.zip` stream import (header-validated) | `SCANNER_IMPORTED_ARCHIVE` |

Missing Scanner telemetry is **never** fabricated from OHLCV or chart indicators, and current `/snapshot` is **never** substituted for an older historical candle.

---

## 5. Provider Health State Mapping

| State | Trigger Condition |
|---|---|
| `NOT_INSTALLED` | `com.siam.perpradarscanner` missing or authority unresolved |
| `PERMISSION_DENIED` | `SecurityException` or signing-key mismatch |
| `NO_DATA` | Empty payload, runtime unavailable with 0 rows, or `FileNotFoundException` |
| `ERROR` | IO / JSON parse failure |
| `STALE` | Runtime/rows present, but scan lag exceeds threshold or timestamp missing |
| `CONNECTED` | Runtime/rows fresh within threshold |
