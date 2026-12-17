# Dashboard (v0.5.1) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A glanceable Dashboard tab (status bar, this trip's fuel estimate, tank/distance/time, coolant/battery/CVT) released as v0.5.1.

**Architecture:** `obd-core` gains a live-totals wrapper around `TripSummarizer`'s existing accumulator so the dashboard's distance/fuel/economy are computed by the same code as the trip card; the recorder publishes a snapshot in `RecorderStatus.Recording`. The app gets a pure `DashboardLogic` (status rules, texts, staleness, units) and a `DashboardScreen` composable that is the first tab.

**Tech Stack:** Kotlin, Jetpack Compose (Material 3), JUnit 5 in `obd-core`, JUnit in `app` unit tests, Gradle.

**Spec:** `docs/superpowers/specs/2026-12-17-dashboard-design.md`

## Global Constraints

- Read-only toward the car: no new PIDs, modes, Honda blocks or commands. Nothing new is stored or exported; no database schema change.
- Values arrive and stay in SI; convert only for display with the existing `Units` object (imperial switch `Prefs.imperial`).
- A dashboard failure must never stop or disturb logging: feeding live totals is wrapped so any exception is caught; after one failure the recorder stops feeding and publishes `live = null`.
- Live economy must equal the trip card's `economy_est_l_per_100km` for the same samples (shared code path, not a copy).
- Status thresholds: MIL `mil_on` = 1.0; coolant `coolant_1` ≥ 108.0 °C; battery `module_voltage` < 12.5 V continuously ≥ 60 000 ms with `rpm` fresh and > 500.0. CVT temperature never turns the status red.
- Staleness: 10 000 ms for `coolant_1`, `module_voltage`, `cvt_fluid_temp`, `rpm`; 60 000 ms for `fuel_level` and `mil_on`. A stale or missing value shows `–` (U+2013) and never triggers an alert.
- Exact texts: `CAR OK`, `CHECK ENGINE LIGHT ON`, `TROUBLE CODE <code>` (+ ` +N more`), `ENGINE HOT <temp>`, `BATTERY NOT CHARGING <volts>`, `Not connected`, `Connecting`, `Waiting for engine`, `Logging paused`, `this trip (estimate)`, `since reconnect (estimate)`, `last trip (estimate)`, `No trips yet`, `Tank`, `Distance`, `Time`, `Coolant`, `Battery`, `CVT (unconfirmed)`.
- Every update installs over the old one: `VERSION` becomes `0.5.1`. No personal details (location, travel plans, VIN, exports, email) in any committed file — the repository is public.
- Commit trailers on every commit:
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>` and `Claude-Session: https://claude.ai/code/session_01HNN6qmYsQVtXz8QQsNnJ54`

## Review Focus

1. Snapshot mid-trip must not change the final summary (wheel fill still pending must not be drained by a snapshot) — pinned in Task 1.
2. A Bluetooth reconnect inside the same trip must not reset the totals; an app restart mid-trip must label them `since reconnect` — pinned in Task 1 (keeper) and Task 2 (label).
3. A stale coolant/voltage value (e.g. reading stopped) must not keep the bar red or start the battery timer — pinned in Task 2.
4. Voltage dipping below 12.5 V during engine start (rpm ≤ 500) or for less than 60 s must not alert — pinned in Task 2.
5. Imperial: economy shows mpg, distance mi, temps °F; economy `–` below 0.5 km — pinned in Task 2.

---

### Task 1: Live trip totals in obd-core

**Files:**
- Modify: `obd-core/src/main/kotlin/com/fitlogger/obd/record/TripSummarizer.kt`
- Modify: `obd-core/src/main/kotlin/com/fitlogger/obd/record/Records.kt`
- Modify: `obd-core/src/main/kotlin/com/fitlogger/obd/record/TripRecorder.kt`
- Test: `obd-core/src/test/kotlin/com/fitlogger/obd/record/LiveTotalsTest.kt` (new), `TripRecorderTest.kt`

**Interfaces:**
- Produces (in `Records.kt`, package `com.fitlogger.obd.record`):
  - `data class LiveTotals(val distanceKm: Double?, val fuelUsedL: Double?, val economyLPer100km: Double?, val complete: Boolean)`
  - `RecorderStatus.Recording` gets a new last parameter `val live: LiveTotals? = null`.
- Produces (in `TripSummarizer.kt`):
  - `class TripSummarizer.Live(val startMs: Long, val complete: Boolean) { fun add(s: Sample); fun snapshot(): LiveTotals }` — wraps a private `Acc`.
  - `class LiveTotalsKeeper { fun forTrip(startedMs: Long, tripAlreadyOpen: Boolean): TripSummarizer.Live }` — returns the kept `Live` when its `startMs == startedMs`, otherwise creates and keeps `Live(startedMs, complete = !tripAlreadyOpen)`. `@Synchronized` is enough.
  - `TripRecorder.run(...)` public overload gets a new last parameter `liveKeeper: LiveTotalsKeeper? = null` (passed through the internal overload into `Recorder`).

- [ ] **Step 1: Write the failing tests** in `LiveTotalsTest.kt`, building sample lists like `TripSummarizerTest` does (speed, maf_a, commanded_lambda, fuel_system_1_status, wheel_speed_avg with source `HondaDecoder.SOURCE`):
  - `snapshot after all samples equals summarize` — feed a trip of ≥ 2 km with both speed and wheel samples into `Live` and into `summarize`; assert `snapshot().distanceKm == n["trip_distance_km"]`, `fuelUsedL == n["fuel_used_est_l"]`, `economyLPer100km == n["economy_est_l_per_100km"]` (within 1e-9), and once more for a trip with speed only (no wheel samples).
  - `snapshots taken after every sample do not change the result` — call `snapshot()` after each `add`; final snapshot equals the summarize values above.
  - `pending wheel fill is counted but not drained` — speed samples after the last wheel sample (within the wheel gap) are included in `snapshot().distanceKm`, and a later wheel sample still classifies them exactly as `summarize` would (assert equality with summarize on the full list).
  - `economy is null below half a kilometre` — 0.3 km trip → `economyLPer100km == null`, `distanceKm` non-null.
  - `keeper keeps totals for the same trip start` — `forTrip(1000, false)` twice returns the same instance with `complete == true`; `forTrip(2000, true)` returns a new instance with `complete == false`; `forTrip(1000, false)` after that returns a new instance.
- [ ] **Step 2: Run** `./gradlew :obd-core:test --tests '*LiveTotalsTest*'` — expect compilation failure.
- [ ] **Step 3: Implement.** Move the distance/fuel/economy arithmetic of `summarize` into one private function used by both `summarize` (after `finishWheel()`, fill = `a.fillKm`) and `Live.snapshot()` (fill = `a.fillKm` + the km of every entry still in `pendingFill`, without removing them). `summarize` output must stay byte-for-byte identical (existing `TripSummarizerTest` must pass unchanged; do not bump `TripSummarizer.VERSION`).
- [ ] **Step 4: Wire the recorder.** In `recordTrip`, after `startedMs` is known: `live = liveKeeper?.forTrip(startedMs, open != null) ?: TripSummarizer.Live(startedMs, open == null)`. Feed every `Sample` appended to `buffer` (raw, decoded and value samples — wheel speed arrives decoded) into `live` inside a `try/catch (e: Exception)` that sets `live = null` on failure. Emit `live = live?.snapshot()` (also caught → null) in the `Recording` status.
- [ ] **Step 5: Recorder test** in `TripRecorderTest.kt`, using its existing fake transport: during a trip with speed answers, a `Recording` status carries `live != null` with `distanceKm > 0`; and a second `run` with the same `LiveTotalsKeeper` that continues the open trip (sink reports `openTripStartMs`) carries on from the first run's distance (≥ it).
- [ ] **Step 6: Run** `./gradlew :obd-core:test` — all pass.
- [ ] **Step 7: Commit** `obd-core: live trip totals for the dashboard`.

---

### Task 2: Dashboard logic (pure, app)

**Files:**
- Create: `app/src/main/kotlin/com/fitlogger/app/ui/DashboardLogic.kt`
- Test: `app/src/test/kotlin/com/fitlogger/app/ui/DashboardLogicTest.kt`

**Interfaces:**
- Consumes: `RecorderStatus` (+ `Recording.live: LiveTotals?`), `TripSummary` (numbers map `n`), `Units.display`, `Units` keys `economy_est_l_per_100km`, `trip_distance_km`, `fuel_level`, `coolant_1`, `module_voltage`, `cvt_fluid_temp`.
- Produces:
  - `enum class DashLevel { OK, ALERT, OFFLINE }`
  - `class BatteryWatch { fun update(latest: Map<String, Pair<Double, Long>>, nowMs: Long): Boolean; fun reset() }` — returns true once the low condition has held ≥ 60 000 ms.
  - `data class DashView(val level: DashLevel, val statusText: String, val headline: String, val headlineLabel: String, val tank: String, val distance: String, val time: String, val coolant: String, val battery: String, val cvt: String)`
  - `fun dashView(recorder: RecorderStatus?, paused: Boolean, nowMs: Long, imperial: Boolean, batteryLow: Boolean, lastTrip: TripSummary?): DashView`

- [ ] **Step 1: Write failing tests** (`DashboardLogicTest`), at minimum:
  - all fresh, normal values → `OK`, `CAR OK`; headline `Units.display("economy_est_l_per_100km", e, false)`, label `this trip (estimate)`.
  - `mil_on` 1.0 fresh → `ALERT`, `CHECK ENGINE LIGHT ON`; `mil_on` 1.0 older than 60 s → not alert.
  - `dtcs = ["P0420","P0171"]` → `TROUBLE CODE P0420 +1 more`; one code → `TROUBLE CODE P0420`.
  - coolant 108.0 fresh → `ENGINE HOT 108.0 °C` (imperial → `226.4 °F`); coolant 115 but 11 s old → `CAR OK` and coolant `–`.
  - priority: MIL and hot together → MIL text.
  - `batteryLow = true` → `BATTERY NOT CHARGING 12.1 V`.
  - `cvt_fluid_temp` 130 fresh → still `CAR OK`, cvt shows the temperature.
  - `BatteryWatch`: 12.2 V with rpm 800 fresh for 59 s → false, at 60 s → true; rpm 400 → false and timer reset; a 12.6 V reading resets; voltage stale (> 10 s) resets.
  - `live.complete == false` → label `since reconnect (estimate)`.
  - `live.economyLPer100km == null` or `live == null` → headline `–`.
  - imperial: economy in mpg, distance in mi.
  - time: `startedMs` 65 min before `nowMs` → `1:05`; 7 min → `0:07`.
  - tank `fuel_level` 62.4 fresh → `62 %`; 61 s old → `–`.
  - not recording: `null`/`Ended` → `OFFLINE`, `Not connected`; `Connecting` → `Connecting`; `Waiting` → `Waiting for engine`; `paused = true` → `Logging paused`. With `lastTrip` → headline from its `economy_est_l_per_100km`, label `last trip (estimate)`, distance from `trip_distance_km`, time from `duration_s`; coolant/battery/cvt/tank `–`. No `lastTrip` → headline `–`, label `No trips yet`.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*DashboardLogicTest*'` — expect failure.
- [ ] **Step 3: Implement** `DashboardLogic.kt` to the interfaces above. Time format `"%d:%02d"` (hours:minutes, `Locale.US`). Distance via `Units.display("trip_distance_km", km, imperial)`. Dash is `–` (U+2013).
- [ ] **Step 4: Run** the test again — pass.
- [ ] **Step 5: Commit** `app: dashboard logic`.

---

### Task 3: Dashboard screen, navigation, release

**Files:**
- Create: `app/src/main/kotlin/com/fitlogger/app/ui/DashboardScreen.kt`
- Modify: `app/src/main/kotlin/com/fitlogger/app/MainActivity.kt`, `app/src/main/kotlin/com/fitlogger/app/TripService.kt`
- Modify: `VERSION`, `docs/HANDOFF.md`; Create: `docs/superpowers/v0.5.1-owner-checklist.md`

**Interfaces:**
- Consumes: `dashView`, `BatteryWatch`, `DashLevel`, `DashView` (Task 2); `LiveTotalsKeeper`, `TripRecorder.run(..., liveKeeper)` (Task 1); `TripService.status: StateFlow<ServiceState>` (`recorder`, `paused`); `RoomTripStore.get(context).closedTrips()` (newest first) + `SummaryJson.decode`.
- Produces: `@Composable fun DashboardScreen(resumeTick: Int)`; `Screen.Dashboard`.

- [ ] **Step 1: Service.** Keep one `LiveTotalsKeeper` for the process (companion object of `TripService`) and pass it to `TripRecorder.run`.
- [ ] **Step 2: Screen.** Black background, white text. Collect `TripService.status`; tick `now` every 1 000 ms; `remember { BatteryWatch() }` updated each tick from `Recording.latest` (reset when not recording); load the newest closed trip's summary on `Dispatchers.IO` when `resumeTick` changes or the recorder leaves `Recording` (failures → treat as no trip). Status bar full width: green `0xFF1B5E20` (OK), red `0xFFB71C1C` (ALERT), grey `0xFF424242` (OFFLINE), text ~32 sp bold. Headline ~88 sp with its label ~20 sp below; tank / distance / time ~40 sp each with small labels; bottom row coolant / battery / CVT ~24 sp. Landscape (width > height via `BoxWithConstraints`): headline block left, the rest right. No scrolling, no clickable elements. Keep the screen on while the composable is shown (pattern from `LearningTestScreen.kt`: `DisposableEffect` adding/clearing `FLAG_KEEP_SCREEN_ON` on `context.findActivity()?.window`).
- [ ] **Step 3: Navigation.** Add `Dashboard` at the end of `enum class Screen`; tabs become `Dashboard`, `Live`, `Trips`, `Settings` (label `Dashboard`); start screen when setup is done becomes `Screen.Dashboard` (pending trip → Trips and setup not done → Setup unchanged); finishing Setup goes to `Screen.Dashboard`.
- [ ] **Step 4: Build** `./gradlew :app:assembleDebug :app:testDebugUnitTest :obd-core:test` — all pass.
- [ ] **Step 5: Release docs.** `VERSION` → `0.5.1`. `docs/superpowers/v0.5.1-owner-checklist.md`: short plain-language steps (install over v0.5.0; app opens on Dashboard; with the car on: green bar, numbers fill in, screen stays on, turn the phone sideways; after the drive the trip card's fuel estimate matches the last dashboard number; imperial switch changes units). `docs/HANDOFF.md`: header "Last updated" line mentions v0.5.1 dashboard in build/released state, and a short section on the dashboard (where the code is, the live-totals rule). No personal details.
- [ ] **Step 6: Commit** `app: dashboard screen (v0.5.1)`.

---

### Task 4: Keep looking for the adapter after a lost link

**Files:**
- Modify: `app/src/main/kotlin/com/fitlogger/app/auto/AutoStartPolicy.kt`, `app/src/main/kotlin/com/fitlogger/app/auto/AutoStartState.kt`, `app/src/main/kotlin/com/fitlogger/app/TripService.kt` (and wherever the probing notification / Live screen text is built, if needed)
- Test: `app/src/test/kotlin/com/fitlogger/app/auto/AutoStartPolicyTest.kt`
- Modify: `docs/superpowers/v0.5.1-owner-checklist.md`, `docs/HANDOFF.md` (one line each)

**Interfaces:**
- `Trigger.RecorderIdle(connected: Boolean = false, hadTrip: Boolean = false, linkLost: Boolean = false)`
- `AutoStartState.onIdle(context, connected, hadTrip, linkLost: Boolean = false)` — must carry out the policy's decision (today the decision of `RecorderIdle` is discarded); reuse the decision execution in `auto/Triggers.kt` (`handleTrigger`'s `when`) rather than duplicating it.

- [ ] **Step 1: Failing policy tests** in `AutoStartPolicyTest`:
  - `RecorderIdle(connected = true, hadTrip = true, linkLost = true)` → `Decision.Probe(PROBE_WINDOW_MS, PROBE_INTERVAL_MS)`, state `probing = true`, `periodicNotBeforeMs` not set to a quiet period (a following `Periodic` is not blocked by a quiet hour once the probe has ended), `backoffStep` unchanged.
  - Same trigger while paused → `Decision.Ignore`; while scanning → `Decision.Ignore`.
  - `RecorderIdle(connected = true, hadTrip = true)` (no link loss) → unchanged behaviour: `Decision.Ignore` and a 60-minute quiet period.
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*AutoStartPolicyTest*'` — fails.
- [ ] **Step 3: Policy.** Implement in `idle()` / `decide()`. Update the class KDoc bullet list.
- [ ] **Step 4: Service.** Add `@Volatile var linkLost = false` to `Session`; set it where the reconnect after `LINK_LOST` fails and the trip is closed (`TripService.kt` ~line 359-363). `reportIdle` passes it. The follow-up probe must start even though `onSessionFinished` then calls `stopSelf(lastStartId)` — verify the new start is not swallowed (a start queued after the old start id keeps the service). While that follow-up search runs, the probing notification and the Live screen show that the adapter was lost (e.g. reuse `ServiceState.lastError` / the existing error line with text `adapter lost – looking again`), cleared on connect as other errors are.
- [ ] **Step 5: Run** `./gradlew :app:assembleDebug :app:testDebugUnitTest` — pass.
- [ ] **Step 6: Docs.** Checklist: one plain line ("If the adapter connection drops while driving, the app now keeps looking for 15 minutes and says so in its notification"). HANDOFF: one line under the v0.5.1 section.
- [ ] **Step 7: Commit** `app: keep looking for the adapter after a lost link`.
