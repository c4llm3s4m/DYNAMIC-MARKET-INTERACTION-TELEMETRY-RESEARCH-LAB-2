# PerpRadarScanner `TelemetryProvider` IPC Contract

> **Verified read-only** against `C:/Users/User/AndroidStudioProjects/PerpRadarScanner`:
> - `app/src/main/java/com/siam/perpradarscanner/telemetry/TelemetryProvider.kt`
> - `app/src/main/AndroidManifest.xml`
> - `app/src/main/java/com/siam/perpradarscanner/data/rule/RuleJson.kt`
> - `app/src/main/java/com/siam/perpradarscanner/data/rule/RuleModels.kt`
> - `app/src/main/java/com/siam/perpradarscanner/data/rule/TelemetryCatalog.kt`
> - `app/src/main/java/com/siam/perpradarscanner/data/rule/RuleEventRecorder.kt`
> - `app/src/main/java/com/siam/perpradarscanner/data/ml/MlHarvestCsvSchema.kt`
>
> PerpRadarScanner was **NOT** modified.

---

## 1. Provider Identity & Access Requirements

| Attribute | Verified Value |
|---|---|
| Host Package | `com.siam.perpradarscanner` |
| Provider Class | `com.siam.perpradarscanner.telemetry.TelemetryProvider` |
| Authority | `com.siam.perpradarscanner.telemetry` |
| Exported | `true` |
| Read Permission | `com.siam.perpradarscanner.permission.READ_TELEMETRY` |
| Protection Level | **`signature`** |
| Transport | `ContentResolver.openFileDescriptor(uri, "r")` → pipe `ParcelFileDescriptor` |
| Supported Modes | `"r"` only (any other mode throws `SecurityException`) |
| `query()` | **Always returns `null`** (no `Cursor` API exposed) |
| `insert()` / `update()` / `delete()` | Throw `UnsupportedOperationException("TelemetryProvider is read-only")` |
| Query Parameters | **None currently supported** (ignored by `UriMatcher` / `openFile`) |

### Android Manifest Requirements for DMIATRL2
```xml
<uses-permission android:name="com.siam.perpradarscanner.permission.READ_TELEMETRY" />

<queries>
    <package android:name="com.siam.perpradarscanner" />
    <provider android:authorities="com.siam.perpradarscanner.telemetry" />
</queries>
```

> **Signing-Key Constraint:** Because `READ_TELEMETRY` uses `android:protectionLevel="signature"`, DMIATRL2 **must** be signed with the exact same signing key as PerpRadarScanner on any physical device or emulator. Otherwise, `openFileDescriptor()` fails with `SecurityException`, which DMIATRL2 maps explicitly to `ProviderHealthState.PERMISSION_DENIED`.

---

## 2. Currently Exposed Routes

| URI | MIME Type | Backing Source | DMIATRL2 Status |
|---|---|---|---|
| `content://com.siam.perpradarscanner.telemetry/rules` | `application/json` | `RuleStore` (`RuleJson.encodeRules`) | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/outcomes` | `text/csv` | `RuleEventRecorder.exportOutcomesCsv()` | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/trajectories` | `text/csv` (streamed) | `RuleEventRecorder.streamBulkTrajectoriesCsv()` | **IN SCOPE** |
| `content://com.siam.perpradarscanner.telemetry/bot_trades` | `text/csv` | `PaperBotEngine.exportClosedPositionsCsv()` | **EXCLUDED** (PaperBot out of scope) |
| `content://com.siam.perpradarscanner.telemetry/bot_archive` | `application/json` | `PaperBotEngine.exportArchiveJson()` | **EXCLUDED** (PaperBot out of scope) |

---

## 3. Verified Payload Schemas

### 3.1 `GET /rules` (`application/json`)
JSON array of `TelemetryRule` serialized with `kotlinx.serialization` (`classDiscriminator = "type"`, `encodeDefaults = true`, `ignoreUnknownKeys = true`):

| Field | Type | Notes |
|---|---|---|
| `id` | `String` | Rule identifier |
| `name` | `String` | User-assigned name |
| `enabled` | `Boolean` | Active flag |
| `timeframeFilter` | `String?` | Optional timeframe scope |
| `cooldownScans` | `Int` | Default `3` |
| `conditions` | `ConditionGroup` | `{ "all": [...], "any": [...] }` |
| `actions` | `List<RuleAction>` | Polymorphic via `"type"`: `alert`, `record_event`, `tag_event`, `paper_bot` (**ignore `paper_bot` in DMIATRL2**) |

Condition variants (`"type"` discriminator):
- `numeric`: `{ field: NumericField, op: GT|GTE|LT|LTE|EQ|DELTA_GTE|DELTA_LTE, value: Double, lookbackScans: Int }`
- `enum`: `{ field: EnumField, op: EQ|NEQ|BECAME|CHANGED_FROM_TO, value: String, fromValue: String?, lookbackScans: Int }`
- `boolean`: `{ field: BooleanField, op: IS|BECAME, value: Boolean, lookbackScans: Int }`

### 3.2 `GET /outcomes` (`text/csv`)
- **Schema Version:** `scanner_outcomes_v2`
- **Columns (33, parse by header name):**
  `id`, `ruleId`, `ruleName`, `tag`, `symbol`, `timeframe`, `triggeredAtMs`, `trackOutcomeMinutes`, `targetAtMs`, `isResolved`, `entryPrice`, `resolvedPrice`, `forwardReturnPct`, `struct`, `tact`, `inv`, `crowd`, `trade`, `oiDeltaPct`, `oi20bPct`, `effortRatio`, `volScale`, `change24hPct`, `confirmedStage`, `oiRegime`, `flowRegime`, `expectedSide`, `directionalReturnPct`, `resolvedAtMs`, `exportSchemaVersion`, `closedDeltaPct`, `buySharePct`, `sellSharePct`

### 3.3 `GET /trajectories` (`text/csv`, streamed pipe)
- **Schema Version:** `scanner_outcome_trajectory_v2` (single-outcome variant in Scanner is `scanner_outcome_trajectory_v1`)
- **Header Groups (parse strictly by header name):**
  - Outcome metadata: `outcomeId`, `ruleId`, `ruleName`, `tag`, `symbol`, `timeframe`, `triggeredAtMs`, `trackOutcomeMinutes`, `targetAtMs`, `isResolved`, `outcomeStatus`, `entryPrice`, `resolvedPrice`, `forwardReturnPct`, `expectedSide`, `directionalReturnPct`, `resolvedAtMs`, `maxFavorableExcursionPct`, `maxAdverseExcursionPct`, `mfeAtMs`, `maeAtMs`, `minutesToMfe`, `minutesToMae`, `minObservedPrice`, `maxObservedPrice`
  - Trajectory window provenance: `historySource`, `matchedEventId`, `requestedPreScans`, `actualPreScans`, `preCoverageStatus`, `requestedPostScans`, `actualPostScans`, `postCoverageStatus`, `matchedConditionsSummary`
  - Per-scan step: `scanLabel`, `scanOffset`, `scanPhase`, `timestampMs`, `stepDeltaSec`, `livePrice`
  - Core scores & flows: `struct`, `tact`, `inv`, `crowd`, `trade`, `oiDeltaPct`, `oi20bPct`, `effortRatio`, `volScale`, `change24hPct`
  - Regimes & flags: `confirmedStage`, `oiRegime`, `flowRegime`, `bearSubStage`, `pendingStage`, `pendingCount`, `warningFlags`, `isChoppy`, `isDeadMarket`, `isHighIntensity`, `isCleanBull`, `isCleanBear`, `isAPlusLong`, `isAPlusShort`, `isNearEarlyBull`, `isLeveragedStandoff`
  - Card 3 / 6 / 7 / 8 / VALT telemetry: `smpeRatio`..`exitClassification`, `closedDeltaPct`, `buySharePct`, `sellSharePct`
  - Trigger-row-only context tail: `preSummaryScanCount`..`preSummaryMaxEffortRatio`, `mktCapturedAtMs`..`mktBtcFundingRatePct`, `ruleSnapshotJson`, `exportSchemaVersion`

### 3.4 Historical Archive Import (Non-IPC): Scanner ML Harvest CSV/ZIP
- **Schema Version:** `4` (`MlHarvestCsvSchema.SCHEMA_VERSION = 4`, SHA-256 `headerFingerprint` over `name:type` joined by `|`)
- **Required Parsing Rule:** Streaming read-only import matching columns **strictly by header name** (never positional index).
- **Timing & Hygiene columns present in v4:** `schemaVersion`, `utcDate`, `symbol`, `timeframe`, `futuresDataPeriodUsed`, `sourceUniverseReason`, `barOpenTimeMs`, `barCloseTimeMs`, `capturedAtMs`, `captureLagMs`, `latestClosedIsLastCandle`, `engineEvalIncludesOpenCandle`, `klineCount`, `isWarmupComplete`, `hasWsTick`, `wsTickAgeMs`, `hasFundingRate`.
- **Telemetry sections:** Closed Kline OHLCV (12), Market/Ticker/WS (9), Card 3 SMPE (14), Card 6 OI Flow + Exit (28), Card 7 Order Flow Wyckoff (21), Card 8 FlowConsensus + Breakdown (50), VALT (10), Stage/Hysteresis/Flags (10), MarketContextSnapshot (10), derived pace/streak (4), `maxClosedEffortRatio20` (1), `closedDeltaPct` (1).

---

## 4. Verified `TelemetryCatalog` DSL Compatibility

PerpRadarScanner exposes:
- **Numeric (34):** `LIVE_PRICE`, `STRUCT`, `TACT`, `INV`, `CROWD`, `TRADE`, `OI_DELTA_PCT`, `OI_20B_PCT`, `SMPE_RATIO`, `DELTA_PCT`, `CLOSED_DELTA_PCT`, `EFFORT_RATIO`, `VOL_SCALE`, `RAW_INTENSITY`, `LATEST_MOVE_PCT`, `CHANGE_24H_PCT`, `QUOTE_VOL_24H`, `BAR_ELAPSED_RATIO`, `EFFORT_PACE`, `CLOSED_EFFORT_RATIO`, `MAX_CLOSED_EFFORT_RATIO_20`, `SR_RANGE_POS_50`, `SR_RANGE_POS_20`, `SR_DIST_TO_LOW_20_PCT`, `CLOSED_5M_SR_RANGE_POS_50`, `CLOSED_5M_SR_DIST_TO_LOW_20_PCT`, `RANGE_WIDTH_20_PCT`, `RET_1_PCT`, `CLOSED_5M_OI_DELTA_PCT`, `CLOSED_5M_OI_20B_PCT`, `PAZ_BLEND_AB`, `OI_DELTA_STREAK_SCANS`, `MARK_INDEX_BASIS`, `FUNDING_RATE`.
- **Enum (8):** `CONFIRMED_STAGE`, `BEAR_SUB_STAGE`, `OI_REGIME`, `OI_20B_REGIME`, `FLOW_REGIME`, `CONSENSUS`, `INTENT`, `TRADEABILITY_TIER`.
- **Boolean (13):** `IS_CLEAN_BULL`, `IS_CLEAN_BEAR`, `IS_A_PLUS_LONG`, `IS_A_PLUS_SHORT`, `IS_NEAR_EARLY_BULL`, `IS_CHOPPY`, `IS_DEAD_MARKET`, `LONG_TRAP`, `SHORT_TRAP`, `LEVERAGED_STANDOFF`, `SQUEEZE_RISK`, `IS_LEVERAGED_STANDOFF`, `HAS_SQUEEZE_RISK`.

---

## 5. Missing Routes Needed from PerpRadarScanner

To achieve **full live Rules / Events / Outcomes / Trajectory / ML Harvest equivalence** without duplicating any Scanner engine inside DMIATRL2, the following read-only routes are **currently missing** from `TelemetryProvider`:

| Proposed Route | Format | Why Needed | Priority |
|---|---|---|---|
| `/health` (or `/status`) | `application/json` | Expose scanner app version, active scan cycle timestamp, active timeframe, universe size, `schemaVersion`, and `headerFingerprint` so DMIATRL2 can accurately report `CONNECTED` vs `STALE` without parsing full CSV payloads. | **High** |
| `/snapshot` (with `?symbol=&timeframe=`) | `application/json` | Expose latest live/recent `ScannerRowState` telemetry (numeric/enum/boolean maps, `barOpenTimeMs`, `barCloseTimeMs`, `capturedAtMs`, `captureLagMs`, missing fields) for chart-driven `Capture Now` and live telemetry inspection. **Without this route, DMIATRL2 cannot receive live Scanner telemetry via IPC.** | **Critical** |
| `/events` (with optional `?symbol=&timeframe=&sinceMs=&limit=`) | `application/json` or streamed `text/csv` | Expose persisted `RecordedRuleEvent` records (including `PRE`/`TRIGGER`/`POST` `RecordedScanPoint` windows) separately from resolved/pending `/outcomes`. | **High** |
| `/ml_harvest` (with optional `?utcDate=&symbol=&timeframe=`) | streamed `text/csv` | Expose Scanner ML Harvest v4 rows over IPC so users do not have to manually export/import ZIP archives for recent observations. | **Medium** |
| Query param filtering (`symbol`, `timeframe`, `sinceMs`, `limit`) | URI params | Avoid transferring full unbounded histories on every poll/refresh and bound IPC memory pressure. | **Medium** |

> Until `/snapshot` is added to PerpRadarScanner (in a separate authorized Scanner task), DMIATRL2 operates honestly with:
> - IPC reads for `/rules`, `/outcomes`, and `/trajectories` (when installed & identically signed),
> - Streaming read-only ML Harvest v4 `.csv`/`.zip` archive import, and
> - `DMIATRL2_CHART_ONLY` provenance on OHLCV/indicator observations where Scanner telemetry is unavailable.

---

## 6. Provider Health State Mapping

| State | Trigger Condition |
|---|---|
| `NOT_INSTALLED` | `com.siam.perpradarscanner` missing or authority `com.siam.perpradarscanner.telemetry` unresolved |
| `PERMISSION_DENIED` | `SecurityException` on `openFileDescriptor()` or unexpected provider package (signing-key mismatch) |
| `NO_DATA` | `FileNotFoundException`, `null` `ParcelFileDescriptor`, empty payload, or `0` records |
| `ERROR` | Any other IO / read / parse exception |
| `STALE` | Records exist, but `latestTimestampMs` is missing or `(checkedAtMs - latestTimestampMs) > staleThresholdMs` |
| `CONNECTED` | Records exist with valid timestamp within `staleThresholdMs` |
