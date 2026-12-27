# DMIATRL2 Architecture Contract (Part 0)

**Full Name:** Dynamic Market Interaction and Telemetry Research Lab 2  
**Package / App ID:** `com.siam.dmiatrl2` *(pending final confirmation before creating remote repository)*  
**Primary Device:** Xiaomi Pad 6 (portrait-first, resizable `sw600dp+` compatible)  
**Stack:** Kotlin `2.2.10`, AGP `9.5.3`, Jetpack Compose Material 3, SQLite (WAL mode), `kotlinx-serialization-json` `1.8.1`, Kotlin Coroutines `1.10.2`

---

## 1. Architectural Principles (Locked)

1. **Standalone project** — independent of old `DMIATRL` and `PerpRadarScanner`.
2. **Zero Scanner engine duplication** — DMIATRL2 will **NOT** recreate:
   - `SmpeEngine`
   - `OrderFlowWyckoffEngine`
   - `OiFlowRegimeEngine`
   - `FlowConsensusEngine`
   - `ValtEngine`
   - `ScannerEvaluator`
3. **Read-only reference discipline** — `PerpRadarScanner` and old `DMIATRL` are strictly read-only.
4. **No telemetry fabrication** — missing Scanner telemetry is NEVER synthesized from OHLCV candles or chart indicators.
5. **Hard scope boundaries:**
   - NO PaperBot
   - NO live trading
   - NO autonomous strategy invention
   - NO embedded AI interpretation
   - NO unbounded market-cycle recording
   - NO automated install/uninstall/testing/clearing on Xiaomi Pad 6 (`23043RP34G`); all device verification runs on `emulator-5554` only.

---

## 2. Module / Package Boundaries

```text
com.siam.dmiatrl2
├── core.telemetry   # PerpRadarScanner IPC client, health mapper, snapshot models, ML Harvest CSV/ZIP importer
├── core.chart       # Historical OHLCV repository/cache, selections (CANDLE/PRICE_LEVEL/RANGE), indicator ports
├── core.rules       # Canonical ResearchRule DSL (BULLISH/BEARISH/NEUTRAL), 3 manual authoring paths
└── core.harvester   # Rules/Events/Outcomes/ML Harvest workflows, t-N..t0..t+N trajectories, bounded persistence
```

### 2.1 `core.telemetry`
- `ScannerIpcContract` — exact authority, permission, URIs, MIME types, schema versions (verified in `docs/scanner_ipc_contract.md`).
- `ScannerTelemetryClient` / `AndroidScannerTelemetryClient` — typed read-only IPC client via `openFileDescriptor(uri, "r")`.
- `ProviderHealthMapper` — deterministic mapping to `CONNECTED`, `STALE`, `NO_DATA`, `PERMISSION_DENIED`, `NOT_INSTALLED`, `ERROR`.
- `TelemetrySnapshot` — preserves `symbol`, `timeframe`, `barOpenTimeMs`, `barCloseTimeMs`, `capturedAtMs`, `captureLagMs`, `provenance`, `availability`, `schemaVersion`, `headerFingerprint`, `methodologyTag`, nullable typed maps, and `missingFields`.
- *(Historical note: `MlHarvestArchiveImporter` / `StreamingMlHarvestImporter` removed in Batch A; `ObservationProvenance.SCANNER_IMPORTED_ARCHIVE` and `SCANNER_IPC_LIVE` stay solely to deserialize pre-existing SQLite rows.)*

### 2.2 `core.chart`
- `ChartTimeframe`, `OhlcvCandle` — chronological OHLCV; gaps preserved explicitly, never interpolated.
- `ChartSelection` — sealed hierarchy:
  - `CandleSelection`: exact candle timestamp, OHLCV, closed/forming state.
  - `PriceLevelSelection`: horizontal price line anchor (**NOT** a telemetry snapshot).
  - `RangeSelection`: start/end timestamps, start/end prices, bar count, gap count.
- `IndicatorPort` — pure contract for future independent ports referenced read-only from old `DMIATRL`:
  - **RAVV V1.2** (`indicator/ravv/*`, ref: `docs/reference/RAVV ADX-Anchored VWAP Matrix V1.2.txt`)
  - **TSI** (`indicator/tsi/*`, ref: `docs/reference/tsi.txt`, fixtures: `btcusdt_15m_candles_tsi.json`, `btcusdt_15m_oi_tsi.json`)
  - **Raw Intensity Tracker** (`indicator/rit/*`, fixture: `btcusdt_15m_real.json`)

### 2.3 `core.rules`
- One canonical versioned `ResearchRule` model (`enabled = false` by default).
- Hypothesis direction: `BULLISH` | `BEARISH` | `NEUTRAL` (describes hypothesis, never inferred from outcomes).
- Three manual authoring paths targeting the same validated `ResearchRule`:
  1. `JSON_EDITOR` — strict JSON editing + validation.
  2. `VISUAL_BUILDER` — slider/dropdown condition builder with AND/OR groups.
  3. `TELEMETRY_SELECTION` — auto-loads all available rule-compatible fields grouped by category for fast pruning; preserves source observation provenance; saves **disabled** by default.
- Compatible with Scanner `TelemetryCatalog` field IDs where supported.

### 2.4 `core.harvester`
- Scanner-equivalent tabs: **Rules**, **Events**, **Outcomes** *(ML Harvest tab and archive writer removed in Batch A)*.
- Chart-driven **Capture Now** (triggered from the chart selection workflow).
- Selectable pre/post trajectory rows (`t-N ... t0 ... t+N`) with distinct `PRE` / `TRIGGER` / `POST` roles and per-row telemetry inspection/rule creation.
- Bounded recording config (`BoundedRecordingConfig`: pre/post counts, interval, cooldown, concurrent sessions, RAM buffer cap, retention days, minimum free space).
- Recording statuses: `COLLECTING`, `COMPLETE`, `INTERRUPTED`, `INCOMPLETE`.
- Outcomes: `BULLISH` (`+raw`), `BEARISH` (`-raw`), `NEUTRAL` (preserves raw `mfePct`/`maePct`, excluded from win rate / avg edge).
- **Exports (`AllowedExportType` — `ScannerParityExporter`):**
  - `OUTCOMES_SUMMARY_CSV` — `scanner_outcomes_v2` (**33 columns**)
  - `SINGLE_OUTCOME_TRAJECTORY_CSV` — `scanner_outcome_trajectory_v1` (**140 columns**)
  - `BULK_TRAJECTORIES_CSV` — `scanner_outcome_trajectory_v2` (**147 columns**, streaming)
  - Emits honest blank cells (`""`) for all 24 `mkt*` columns and any field absent on `TrajectoryPoint` (never coerced to `0`, `0.0`, or `false`). `ML_HARVEST_EXPORT` removed in Batch A; `RestrictedExporter` / `TRAJECTORY_EXPORT` replaced in Batch C.

---

## 3. Provenance Rules (Mandatory on Every Observation)

| Tag | Meaning | When Applied |
|---|---|---|
| `SCANNER_IPC_LIVE` | Live/recent telemetry received from `PerpRadarScanner` IPC | Snapshot fetched over `TelemetryProvider` |
| `SCANNER_IMPORTED_ARCHIVE` | Historical telemetry imported from Scanner ML Harvest CSV/ZIP | Header-validated archive row |
| `DMIATRL2_CHART_ONLY` | Chart OHLCV / pure indicator observation without Scanner telemetry | Manual capture or candle selection when IPC/archive data is absent |

- Observations from different provenances are stored and displayed explicitly — **never** silently merged or upgraded.
- A live capture on a closed candle is NOT automatically reclassified as an imported archive.
- Price-line selections (`PriceLevelSelection`) cannot be saved as telemetry observations.

---

## 4. Planned SQLite Schema Outline (WAL Mode, Isolated Tables)

Future implementation will use separate, WAL-mode tables with strict retention isolation:

1. **`candles`** — `(symbol, timeframe, open_time_ms)` PK; `close_time_ms, open, high, low, close, volume, is_closed`. Local OHLCV cache only.
2. **`telemetry_archive`** — `observation_id` (SHA-256) PK; `symbol, timeframe, bar_open_ms, bar_close_ms, captured_at_ms, capture_lag_ms, provenance, availability, schema_version, header_fingerprint, source_entry, payload_json`. Read-only imported Scanner archive rows (never pruned by live harvest retention).
3. **`research_rules`** — `rule_id` PK; `name, revision, enabled, direction, authoring_path, updated_at_ms, rule_json`.
4. **`research_rule_revisions`** — `(rule_id, revision)` PK; `saved_at_ms, rule_json`. Immutable revision snapshots for pinned outcome provenance.
5. **`harvest_sessions`** — `session_id` PK; `mode, status, rule_id, rule_revision, config_json, started_at_ms, updated_at_ms, recorded_count, interrupted_reason`. Orphaned `RUNNING` sessions recover to `INTERRUPTED` on startup.
6. **`recorded_events`** — `event_id` PK; `session_id, rule_id, rule_revision, direction, symbol, timeframe, trigger_ts_ms, captured_at_ms, provenance, availability, recording_status, target_pre, target_post, sampling_interval_ms, missing_fields_json`.
7. **`trajectory_points`** — `(event_id, step_offset)` PK; `role, timestamp_ms, bar_open_ms, is_closed, price, provenance, availability, numeric_json, enum_json, boolean_json, missing_fields_json`.
8. **`tracked_outcomes`** — `outcome_id` PK; `event_id, rule_id, rule_revision, direction, symbol, timeframe, status, triggered_at_ms, expires_at_ms, resolved_at_ms, entry_price, current_price, exit_price, raw_return_pct, directional_return_pct, mfe_pct, mae_pct, missing_fields_json`.
*(ML Harvest daily archive writer removed in Batch A; existing `imported_snapshots` SQLite rows remain readable.)*

---

## 5. Planned Permissions & Incremental Roadmap

- **Part 0 (Current — STOP here for review):** Project scaffold, `READ_TELEMETRY` + `<queries>`, `core.*` contracts, IPC contract doc, architecture doc, JVM unit test skeleton.
- **Part 1:** Historical OHLCV retrieval/cache (`INTERNET` permission added here), chart renderer, candle/price/range selection, independent indicator ports (RAVV V1.2, TSI, RIT).
- **Part 2:** `core.telemetry` ML Harvest CSV/ZIP streaming importer + live IPC polling (once `/snapshot` & `/health` are added to PerpRadarScanner).
- **Part 3:** `core.rules` validator, JSON/Visual/Telemetry-Selection authoring UI, immutable revision persistence.
- **Part 4:** `core.harvester` SQLite WAL store, bounded buffers, Capture Now from chart, Scanner-style 10-column trajectory tables, outcomes/MFE/MAE, restricted streaming exports.
