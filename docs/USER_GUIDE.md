# DMIATRL2 User Guide

**Dynamic Market Interaction and Telemetry Research Lab (`com.siam.dmiatrl2`)**

> Grounded in `main` baseline `a8796e2` (Parts 0–3 complete). Every tab name, button label, badge, IPC route, and status string in this guide matches the current implemented UI.

---

## 1. Overview & Mental Model

DMIATRL2 is a **user-directed market research workbench** for inspecting historical perpetual futures charts alongside authentic telemetry from **PerpRadarScanner**, authoring explicit research hypotheses (rules), inspecting pre/trigger/post trajectories, and exporting research datasets.

**What DMIATRL2 intentionally excludes:**
- No PaperBot execution or PaperBot tabs.
- No live trading or order placement.
- No embedded AI interpretation or autonomous strategy invention.
- No fabricated telemetry or unbounded background market-cycle recording.

**Core Research Loop:**

```text
Observe -> Select -> Inspect -> Hypothesize (Rule) -> Record Trajectory -> Compare Outcomes -> Refine or Reject
```

Every observation in DMIATRL2 carries an explicit provenance tag so chart-only OHLCV records, live Scanner IPC snapshots, and imported archive rows are never confused.

---

## 2. Primary Workspace: The Trading Chart

The main screen is a portrait-first, resizable multi-pane Jetpack Compose Canvas chart optimized for phone and tablet screens (including Xiaomi Pad 6 portrait mode).

### Header Bar Controls
- **Symbol Picker (`BTCUSDT ▾`)**: Opens `Select Futures Symbol` with search over Binance USD-M perpetual futures contracts (`/fapi/v1/exchangeInfo`).
- **Live Readout Price**: Shows the close price of the active crosshair bar (or latest bar), colored green (`close >= open`) or red.
- **`Studio`**: Opens the full-screen **Rule Studio & Harvester** sheet, passing the current symbol, timeframe, and latest captured snapshot (if matched).
- **IPC Status Pill (`IPC: Connected` / `IPC: Stale` / `IPC: No Data` / `IPC: Permission Denied` / `IPC: Not Installed` / `IPC: Error`)**: Tapping opens the **Telemetry & IPC Status** dialog.
- **Refresh (`↻`)**: Refreshes `/health`, live klines, and OI data.

### Timeframe & Indicator Strip
- **Timeframes**: `1m`, `5m`, `15m`, `30m`, `1h`, `4h`, `1D` — fetched natively from Binance `/fapi/v1/klines` with local memory + SQLite WAL caching.
  - **1m Open Interest Note**: Binance `/futures/data/openInterestHist` does not serve native `1m` OI (requests clamp `"1m" -> "5m"`). DMIATRL2 **never** fabricates `1m` OI onto `1m` candles; the TSI pane displays `OI cadence mismatch (1m < 5m)` honestly.
- **Indicator Toggles** (strictly decoupled from rule evaluation):
  - **`RAVV`**: RAVV V1.2 (ADX-anchored VWAP + cloud bands + high-ADX cyan candle tinting).
  - **`TSI`**: Trend Strength Index (backed by Binance OI history with 30-day retention handling).
  - **`RIT`**: Raw Intensity Tracker (VALT style, bottom histogram + baseline SMA).

### OHLCV Readout Strip & Gestures
- Compact single-line strip: `O`, `H`, `L`, `C`, **`CLSD`** (closed candle) or **`OPEN`** (forming candle), and compact UTC open timestamp (e.g., `12-25 08:00Z`).
- **Pan**: Drag left/right to move through history; dragging right pulls older candles from the left and triggers bounded historical pagination automatically.
- **Zoom**: Pinch to adjust bar width.

### Four Interaction Modes (Bottom Toolbar)
1. **`Crosshair`**: Browse candles freely and inspect OHLCV values across aligned panes without placing a selection.
2. **`Candle`**: Select a single bar (timestamp, OHLCV, `CLOSED`/`FORMING` state). Unlocks `Inspect Telemetry`, `Capture Now`, and `Create Rule`.
3. **`Price Line`**: Place a horizontal reference line (`anchor only — NOT telemetry`). **`Capture Now` is intentionally hidden** in this mode because a price coordinate is not a telemetry observation.
4. **`Range`**: Tap a start candle and an end candle to shade a window showing bar count, gap count (`gaps=0`), and UTC start/end timestamps. Unlocks `Inspect Telemetry` and `Create Rule`.
- **`Clear`**: Appears whenever a selection or pending range start is active.

### `Inspect Telemetry`, `Capture Now`, & Provenance Tags
- **`Inspect Telemetry`** opens **Telemetry & IPC Status**, showing:
  - PerpRadarScanner `/health` summary (`Universe`, `Rows`, `WS`, `ML Harvest v4`, header fingerprint `fp=...`, scan lag).
  - Strict `/snapshot?symbol=<sym>&timeframe=<tf>` match status for the selected candle.
  - TSI OI availability (`OI Status (TSI)`) and local saved capture count.
- **`Capture Now`** (single `Candle` selection only) queries live `/snapshot` with strict timeframe equality and tags the saved capture honestly:
  - **`SCANNER_IPC_LIVE`**: Saved only when a fresh Scanner `/snapshot` row matches the exact symbol, exact timeframe, and exact bar open/close window.
  - **`DMIATRL2_CHART_ONLY`**: Saved when the selected candle is historical, Scanner is stale/unavailable, or timeframe does not match. DMIATRL2 **never** substitutes current live telemetry for an older historical candle.
  - **`SCANNER_IMPORTED_ARCHIVE`**: Assigned to rows streamed from a header-validated Scanner ML Harvest `.csv` or `.zip` archive in the **ML Harvest** tab.

---

## 3. Rule Studio & Harvester (4 Tabs)

Tap **`Studio`** in the chart header (or **`Create Rule`** from a selected chart observation) to open **Rule Studio & Harvester**. There is **no PaperBot tab**.

The header shows live IPC health (`IPC: ...`), a refresh icon (`↻`), and close (`✕`).

### Tab 1: `Rules` (3 Manual Authoring Methods)
All three methods share the exact same canonical `ResearchRule` model stored in SQLite with immutable revision history (`rev.1`, `rev.2`, …). Switching between the **`JSON Editor`**, **`Visual Builder`**, and **`From Telemetry`** pills while editing **preserves your active draft losslessly**. Starting from **`Saved (N)`** opens a fresh draft for the chosen method.

Each saved rule card displays its name, direction badge (**`BULLISH`**, **`BEARISH`**, or **`NEUTRAL`**), an enable/disable switch, revision/authoring path/timeframe/condition count summary (plus `from t-N` when seeded from a trajectory row), **`Edit Visual`**, **`Edit JSON`**, and delete.

#### Method 1: `JSON Editor`
- Direct editing of canonical `ResearchRule` JSON (`schemaVersion`, `id`, `name`, `revision`, `enabled`, `direction`, `symbolScope`, `timeframeScope`, `cooldownScans`, `trackOutcomeMinutes`, `rootLogic`, `groups`, `provenance`).
- Tap **`Validate & Save Rule`** to run schema and catalog validation with explicit error messages.

#### Method 2: `Visual Builder`
- Header displays an explicit **`ENABLED`** / **`DISABLED`** badge.
- **Metadata Controls**: `Rule Name`, hypothesis direction (**`BULLISH`** / **`BEARISH`** / **`NEUTRAL`**), root combinator (**`AND`** / **`OR`**), optional timeframe scope (`1m`, `5m`, `15m`, …), `Cooldown`, `Horizon (m)`, and enable/disable switch.
- **Logical Groups**: Each group card (`Group 1`, `Group 2`, …) has its own **`AND`** / **`OR`** combinator toggle, **`+ Add Condition`**, and group delete. Use **`+ AND Group`** / **`+ OR Group`** to compose multi-group rules.
- **Inline Condition Editors**:
  - **Numeric fields**: Operator dropdown (`>`, `>=`, `<`, `<=`, `==`, `!=`, `BETWEEN`, `≈`), synchronized slider + exact scientific-free text input (supports negatives and decimals). **Typing a value outside the slider hint range is preserved verbatim without silent clamping** (highlighted in amber with a hint). **`BETWEEN`** displays paired `Min` and `Max` inputs.
  - **Categorical / Enum fields**: Exact case-sensitive Scanner strings verified against PerpRadarScanner engines (e.g., `"NEW LONGS"`, `"EXPANSIVE SELLING"`, `"EARLY / ESTABLISHED BEAR"`, `"DO NOT TOUCH"`). Operators: `==`, `!=`, and multi-select **`IN`**.
  - **Boolean fields**: Clean **`TRUE`** / **`FALSE`** segmented toggle (`==`).
- **Inline Validation**: Invalid numbers, empty `IN` selections, or `Min > Max` ranges display red inline hints (e.g., `Min must be <= Max`) and block saving while keeping your typed input intact.
- Tap **`Save ResearchRule`** to persist or **`Inspect JSON`** to view the exact serialized `ResearchRule`.

#### Method 3: `From Telemetry` (Telemetry-Based Creation)
- Pick a live `/snapshot` row (e.g., `BTCUSDT 5m · 36 nums · Scanner IPC Live`), an imported ML Harvest snapshot, a chart capture, or a trajectory table row.
- Automatically loads **every available, rule-compatible measurement** grouped by category (`PRICE STRUCTURE`, `OI POSITIONING`, `ORDER FLOW`, `CAMPAIGN CARD8`, `CONTEXT`). Missing, `NaN`, or unsupported fields are never auto-selected.
- **Fast Pruning**:
  - Category-level **`All`**, **`None`**, and **`Remove Group`** buttons.
  - Individual condition checkboxes + inline operator/threshold editing on every enabled condition (reusing the same `InlineConditionEditor`).
  - **`Filter fields (keeps selections)`** search box — filtering never drops hidden selections.
  - Live `Selected conditions: N · Provenance: ...` counter.
- **Safety Default**: **`Save Disabled Draft`** **always saves `enabled = false`** so you must explicitly review and enable a rule before it is active. Use **`Inspect JSON`** anytime to verify provenance and exact timestamps.

---

### Tab 2: `Events`
- Displays persisted and IPC-synced observation events and trajectory windows, including recording status (`COLLECTING`, `COMPLETE`, `INTERRUPTED`, `INCOMPLETE`), point counts, and provenance.
- Tap **`Pull /trajectories`** to stream trajectory windows from PerpRadarScanner's `/trajectories` pipe.
- **Correlated-Trigger Caveat**: Many triggers firing on the same active symbol in a short span are **correlated observations**, not independent statistical proof of edge. Always inspect timeframe, step spacing, and symbol diversity before drawing conclusions.
- **Selectable Trajectory Table**: Tap any event card to open the compact Scanner-style trajectory dialog (`<SYMBOL> · <TF> Trajectory`):
  - Columns: `Step` (`t-N`, `t0`, `t+N`), `Phs` (`PRE`, `TRI`, `POS`), `Δs`, `Price`, `STR`, `TAC`, `INV`, `CRD`, `TRD`, `OI%`, `FLW%`, `Stage`, `OI Reg`, `Flow Reg`.
  - Tap **any** row (including non-`t0` rows like `t-2` or `t+3`) to inspect its counts (`nums`, `enums`, `bools`, `missing`) and tap **`Create Rule from <step> (Disabled Draft)`** to seed **Method 3** from that exact row's telemetry and step provenance.

---

### Tab 3: `Outcomes`
- Displays tracked forward outcomes synced from `/outcomes` (`PENDING` / `RESOLVED`), entry vs. current/exit price, direction badge, and return readouts:
  - **`BULLISH`** / **`BEARISH`**: Shows directional return (`Dir return`) relative to the rule's hypothesis alongside `raw` return (and MFE/MAE in underlying outcome calculations).
  - **`NEUTRAL`**: Shows **`Raw move`** only (`neutral — no win/loss`) with no directional sign imposed.
- Missing measurements remain blank/omitted and are never coerced to zero.

---

### Tab 4: `ML Harvest`
- Shows **`Scanner ML Harvest Status (/health)`**:
  - `Schema v4 · Enabled=... · Date=YYYY-MM-DD`
  - SHA-256 `Fingerprint: ...`
  - `Universe`, `Live Rows`, `Active TFs`
  - `Local imported/streamed snapshots: N`
- **`Stream /ml_harvest`**: Streams schema v4 rows directly over Scanner's read-only IPC pipe and persists them locally.
- **`Import CSV / ZIP`**: Opens the system file picker to stream-import read-only `.csv` or `.zip` ML Harvest archives, validated **strictly by header name** (never positional column index).

---

## 4. Two Practical Worked Examples

### Example A: Investigating a Developing Rejection on the Chart
1. On the chart, select your target symbol (e.g., `BTCUSDT`) and switch to a timeframe Scanner is actively scanning (e.g., `5m`).
2. Tap **`Candle`** in the bottom toolbar, then tap the rejection candle of interest.
3. Tap **`Inspect Telemetry`** to verify whether PerpRadarScanner reports `IPC: Connected` and whether a fresh `SCANNER_IPC_LIVE` row matches that exact candle (if the bar is older, DMIATRL2 honestly uses `DMIATRL2_CHART_ONLY`).
4. Tap **`Capture Now`** to persist the observation with exact timestamp and provenance.
5. Tap **`Create Rule`** (or open **`Studio` → `Rules` → `From Telemetry`** and pick the live `BTCUSDT 5m` snapshot).
6. In the Method 3 draft:
   - Choose **`BEARISH`** as the hypothesis direction.
   - Use **`Remove Group`** or **`None`** on categories you do not want to constrain (e.g., drop `CONTEXT` flags to avoid overfitting).
   - Refine remaining thresholds inline (e.g., change `OI_DELTA_PCT` operator to `BETWEEN` or adjust `STRUCT` with the slider/text input).
7. Tap **`Save Disabled Draft`**. The rule saves **disabled** with `SCANNER_IPC_LIVE` provenance and exact reference timestamp preserved.

### Example B: Refining a Hypothesis from a Non-`t0` Trajectory Row
1. Open **`Studio` → `Events`**.
2. Tap **`Pull /trajectories`** (or tap an already synced event card) to inspect a recorded window.
3. Inside the trajectory table, scroll horizontally and compare `PRE` rows (`t-3`, `t-2`, `t-1`) and `POST` rows (`t+1`, `t+2`, `t+3`) against `t0` to spot where positioning or flow shifted **before** the original trigger.
4. Tap that specific non-`t0` row (for example, `t-2` or `t+3`).
5. Tap **`Create Rule from t-2 (Disabled Draft)`**.
6. DMIATRL2 opens **Method 3** seeded strictly from **`t-2`**'s telemetry (not `t0`), with `from t-2` provenance preserved.
7. Prune unneeded fields, pick `BULLISH` / `BEARISH` / `NEUTRAL`, verify with **`Inspect JSON`**, and tap **`Save Disabled Draft`**.

---

## 5. Exports Policy

Exports in **Rule Studio → `ML Harvest` → `Permitted Exports (STRICTLY RESTRICTED)`** are intentionally limited to **exactly two** streaming CSV exports:

1. **`Trajectory Export`** (`dmiatrl2_trajectories.csv`) — exports recorded `t-N..t0..t+N` trajectory rows with `eventId`, `ruleId`, `ruleName`, `direction`, `symbol`, `timeframe`, `recordingStatus`, `provenance`, `stepOffset`, `role`, `timestampMs`, `price`, core scores, OI/flow values, stage/regimes, and `missingFields`.
2. **`ML Harvest Export`** (`dmiatrl2_ml_harvest.csv`) — exports locally imported/streamed snapshots with timing, lag, `provenance`, `availability`, `schemaVersion`, numeric/enum telemetry, and `missingFields`.

Unrelated exports (general copy CSV, share CSV, generic event/outcome CSVs) are excluded by design. Both permitted exports preserve provenance and missing-data markers for downstream analysis in PerpRadarAnalyzer / PerpRadarML.

---

## 6. Troubleshooting & IPC Status Reference

All IPC reads use `ContentResolver.openFileDescriptor(uri, "r")` against authority `com.siam.perpradarscanner.telemetry` (protected by `android:protectionLevel="signature"` permission `com.siam.perpradarscanner.permission.READ_TELEMETRY`). PaperBot routes (`/bot_trades`, `/bot_archive`) are excluded.

| Status String / Badge | Meaning | What To Do |
|---|---|---|
| **`IPC: Connected`** | Scanner `/health` responded with a fresh completed scan within the staleness threshold (`180s`). | Ready for live `SCANNER_IPC_LIVE` captures and `/ml_harvest` streaming. |
| **`IPC: Stale`** | Scanner is installed and has runtime/rows, but its last completed scan lag exceeds the threshold (Scanner idle or backgrounded) or lacks a verifiable timestamp. | Open PerpRadarScanner and run a fresh scan cycle, then tap **`↻`** in DMIATRL2. Stale rows are never used to overwrite live captures. |
| **`IPC: No Data`** | Either Scanner returned 0 matching rows, the selected chart timeframe does not strictly match Scanner's active timeframes (e.g., chart on `15m` while Scanner scans `5m`), or an older Scanner APK lacks `/health` & `/snapshot`. | Confirm Scanner's active timeframes match your chart timeframe, or update Scanner to the build exposing `/health` and `/snapshot`. |
| **`IPC: Permission Denied`** | `SecurityException` or provider package mismatch — `READ_TELEMETRY` signature check failed. | Reinstall DMIATRL2 and PerpRadarScanner signed with the **same signing key / keystore**. |
| **`IPC: Not Installed`** | `com.siam.perpradarscanner` is missing or authority `com.siam.perpradarscanner.telemetry` could not be resolved. | Install PerpRadarScanner, or continue working offline with `DMIATRL2_CHART_ONLY` captures and imported ML Harvest `.csv`/`.zip` archives. |
| **`IPC: Error`** | Unexpected IO or JSON parsing error while reading a pipe. | Tap **`↻`** to retry; check Scanner runtime state if it persists. |

### Strict Timeframe Matching Rule
DMIATRL2 passes `timeframe` verbatim in `/snapshot`, `/events`, `/outcomes`, `/trajectories`, and `/ml_harvest` query parameters (`symbol`, `timeframe`, `sinceMs`, `limit`). It **never** clamps `"1m"` to `"5m"` for IPC filtering — if you view `15m` while Scanner only scans `5m`, DMIATRL2 honestly reports no matching `/snapshot` row rather than serving `5m` telemetry under a `15m` label.

---

## 7. Known Current Limitations

- **REST Polling Only on Chart**: Chart candles refresh on load, timeframe/symbol change, pagination, and manual **`↻`** rather than live WebSocket ticks.
- **Numeric Group Header Label Quirk**: Opening a rule created in Method 1/2 with a numeric group ID like `"grp-1"` inside the **`From Telemetry`** view displays `1` as the group header label (Method 3 category drafts display full names such as `PRICE STRUCTURE`).
- **No Built-In Search/Filter on `Events` Tab**: The **`Events`** tab lists synced/persisted windows in chronological order without a symbol/rule filter bar yet.
- **No Background Rule Evaluation Engine Inside DMIATRL2**: Live scanning and rule evaluation execute in PerpRadarScanner; DMIATRL2 consumes Scanner's telemetry, rules, events, outcomes, trajectories, and ML Harvest data via read-only IPC and local archive imports.
