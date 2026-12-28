# DMIATRL2 User Guide (Standalone Edition)

**Dynamic Market Interaction and Telemetry Research Lab** — a standalone, user-directed Android market research workbench for Binance USD-M perpetual futures.

> **No PerpRadarScanner APK required.** DMIATRL2 runs its own pure-Kotlin V5 engine pipeline (`DMIATRL2_LOCAL_ENGINE`), multi-timeframe scheduler, rule event recorder, and outcome tracker directly on the device. There is no PaperBot, no live trading, no autonomous strategy invention, and no embedded AI interpretation. The ML Harvest archive writer/importer/tab was removed in Batch A.

---

## 1. Overview & Mental Model

Core research loop:

`Observe (Chart / Local Scanner) → Select → Inspect → Hypothesize (Rule) → Record Trajectory → Review Outcomes → Refine or Reject`

Every observation carries an explicit provenance tag — missing fields are recorded honestly and **never coerced to `0.0`**:

- **`DMIATRL2_LOCAL_ENGINE` (`Local Engine`)** — Computed locally by DMIATRL2's ported pure-Kotlin V5 pipeline from live Binance Futures REST data (`klines` + `takerBuyBaseVolume`, `openInterestHist`, `topLongShortPositionRatio`, `globalLongShortAccountRatio`, `premiumIndex`, `ticker/24hr`).
- **`DMIATRL2_CHART_ONLY` (`Chart Only`)** — OHLCV candle saved without a matching local V5 snapshot (e.g., an older historical candle selected on the chart).
- **`SCANNER_IMPORTED_ARCHIVE` (`Scanner Archive`)** — Legacy provenance tag retained solely so pre-existing SQLite snapshot rows remain readable.

---

## 2. Primary Workspace: The Trading Chart

- **Symbol & Timeframe Selector:** Fetches native Binance USD-M perpetual `/fapi/v1/klines` (`1m`, `5m`, `15m`, `30m`, `1h`, `4h`, `1D`) cached in SQLite (`dmiatrl2_chart.db` v2) including nullable `taker_buy_base_volume` for offline order-flow delta accuracy.
  - Note: Binance `/futures/data/*` (OI and long/short ratios) has no native `1m` endpoint, so `1m` requests clamp strictly to `5m` and display honest mismatch metadata.
- **Standalone Header Status Pill (`Local: Idle` / `Local: Scanning` / `Local: N rows`):** Replaces the retired IPC badge. Tap it to open **Local Telemetry & Engine Status**, which runs the local V5 pipeline on the active chart and displays `STRUCT`, `TACT`, `INV`, `CROWD`, `TRADE`, `SMPE`, `OI Δ%`, `Delta%`, `Effort`, `VALT`, `Basis%`, `Fund%`, `Stage`, `OI Reg`, `Flow`, `Intent`, `Tier`, and any `missingFields`.
- **Independent Indicator Toggles & Settings (`RAVV`, `TSI`, `RIT` + Gear):** Pure-Kotlin ports decoupled from rule evaluation. Tap the gear button next to the indicator pills to customize inputs, visibility, colors, or reset to defaults (persisted locally via `SharedPreferences`).
- **Four Interaction Modes:**
  1. **Crosshair** — Pan/zoom and inspect OHLCV.
  2. **Candle** — Select a single closed or forming bar.
  3. **Price Line** — Place a horizontal anchor (**explicitly NOT a telemetry snapshot**).
  4. **Range** — Select a multi-bar start/end window.
- **`Capture Now` & `Captures (N)`:**
  - Checks for an **exact timestamp-matched** `DMIATRL2_LOCAL_ENGINE` snapshot (from `LocalMarketScheduler` or `LocalTelemetryEvaluator`). If matched, tags **`DMIATRL2_LOCAL_ENGINE`**; otherwise falls back honestly to **`DMIATRL2_CHART_ONLY`**. Never substitutes live telemetry for an older historical candle.
  - Tap **`Captures (N)`** to browse, reopen, or delete saved captures across restarts.

---

## 3. Rule Studio & Harvester (3 Tabs)

Tap **`Studio`** in the chart header to open **Rule Studio & Harvester** (no PaperBot tab, no ML Harvest tab).

### A. Rules Tab
- **Local Scanner Control Bar (Foreground-Scoped):**
  - Edit the comma-separated **Watchlist** (default `BTCUSDT, ETHUSDT, SOLUSDT`).
  - Toggle timeframes (`1m`, `5m`, `15m`, `1h`).
  - Tap **`Scan Once`** for an immediate cycle, or **`Start` / `Pause`** for foreground polling behind the shared `2,400/min` `BinanceRateLimiter`.
  - Tap any live snapshot chip (e.g., `SOL 5m · S95 T86`) to jump directly into **Method 3: From Telemetry**.
- **Three Manual Authoring Methods** (one canonical `ResearchRule` model with lossless switching):
  1. **JSON Editor** — Manual edit, schema validation, direction (`BULLISH` / `BEARISH` / `NEUTRAL`), `cooldownScans`, `trackOutcomeMinutes`, timeframe/symbol scope.
  2. **Visual Builder** — Synchronized sliders + exact numeric inputs (no silent clamping), `BETWEEN` ranges (`min <= max` validation), exact case-sensitive enum dropdowns, multi-select `IN`, boolean toggles, and explicit `AND` / `OR` group combinators.
  3. **From Telemetry** — Auto-loads all available rule-compatible fields grouped by category (`Price / Structure`, `OI / Positioning`, `Order Flow`, `Campaign / Card 8`, `Context & Flags`) with `All` / `None` / `Remove Group` pruning. **Always saves `DISABLED` by default.**
- **Local Rule Evaluation Runner:**
  - **`Run Live`** evaluates the saved rule against current `DMIATRL2_LOCAL_ENGINE` snapshots.
  - **`Replay Harvest`** evaluates the saved rule against all locally stored/imported ML Harvest snapshots in SQLite.
  - Reports total rows scanned, matches, `cooldownScans` suppressions, missing-field skips, per-symbol/TF breakdowns, and **`From Match`** buttons to refine hypotheses.

### B. Events Tab
- Displays locally triggered rule trajectories (`t-N ... t0 ... t+N`) tagged `Local Engine` alongside any previously stored records.
- Leftover `COLLECTING` windows from an app kill are automatically marked **`INTERRUPTED`** on startup while preserving genuine `PRE`/`TRIGGER` points verbatim (missing `POST` bars are never fabricated).
- Includes compact **symbol/rule search + direction/timeframe filter bar**.
- Tap any card to open the **wide 18-column selectable trajectory sheet** (`PRE` / `TRIGGER` / `POST`, numeric ratios, boolean flags, exact missing-field names). Tap any row (including non-`t0` rows) to seed Method 3.

### C. Outcomes Tab
- Tracks forward outcomes linked to triggered local rules with provenance labels, compact filter bar, `MFE`/`MAE`, excursion timing (`minutesToMfe` / `minutesToMae`), and missing-field coverage.
- `BULLISH` and `BEARISH` report directional returns; **`NEUTRAL`** reports **raw movement only (no win/loss label)**.
- Tap any outcome card to open its linked trajectory sheet or seed Method 3.
- **Scanner-Parity CSV Exports** (RFC-4180, `Locale.US` plain decimals, honest blank cells `""` — missing or unavailable columns are never coerced to `0`/`0.0`/`false`):
  - **`Export Outcomes CSV`** (Outcomes toolbar) — `scanner_outcomes_v2` (**33 columns**), one row per tracked outcome with forward/directional returns, trigger telemetry, `expectedSide`, and `exportSchemaVersion`.
  - **`Export Bulk Trajectories CSV`** (Outcomes toolbar, streaming) — `scanner_outcome_trajectory_v2` (**147 columns**), `PRE` / `TRIGGER` / `POST` rows across all outcomes/events with outcome/coverage columns (`27 cols`), `preSummary*` (`14 cols`), and pure Scanner `ruleSnapshotJson` emitted on `TRIGGER` rows.
  - **`Export Single CSV`** (each Outcome card + Trajectory sheet header) — `scanner_outcome_trajectory_v1` (**140 columns**), `PRE` / `TRIGGER` / `POST` rows for one outcome/event with summary/MFE/MAE, `preSummary*`, and `ruleSnapshotJson` repeated on every row.
  - Note: All 24 market-breadth `mkt*` columns and Scanner-only fields absent on `TrajectoryPoint` (e.g., `pendingStage`, `smpeRegime`, `globalLsRatio`, `rawStruct`, `exitClassification`) are emitted honestly blank.

---

## 4. Known Current Limitations & Background Mode
- **Opt-in `dataSync` Foreground Service:** Tapping **`Start`** launches `ScannerForegroundService` with an ongoing low-priority notification (`Pause` button included) backed by an app-scoped `LocalScannerRuntime`, so active scans and `POST` trajectory collection continue in the background. On Android 15+, the system enforces a 6-hour daily `dataSync` limit (`onTimeout` pauses cleanly and posts a resume alert). On Xiaomi/HyperOS, set Battery Saver to **No restrictions** and enable **Autostart** for uninterrupted sessions.
- **In-memory `PRE` ring buffers:** Rolling `PRE` buffers rebuild on process start; in-flight `COLLECTING` windows are honestly transitioned to `INTERRUPTED` on restart, while overdue `PENDING` outcomes catch up via closed klines with honest unobserved intermediate MFE/MAE notes.
- **Historical snapshots table preserved read-only:** The `imported_snapshots` SQLite table remains intact for Replay Evaluation and `findSnapshotForBar(...)`; ML Harvest CSV archive writing/importing/exporting has been removed.
