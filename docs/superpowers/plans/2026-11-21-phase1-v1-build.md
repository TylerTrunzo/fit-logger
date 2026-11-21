# Phase 1 (1A + 1B + 1C) v1 Build Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn the Phase 0 capture app into the v1 logger in one build: decoded readings polled in speed tiers, phone GPS, trips with automatic start/end and summaries in an on-phone database (1A); hands-free start and stop with a cheap waiting state (1B); one-button exports (Excel workbook incl. sheets matching the owner's master workbook, full zip, README) plus automatic backups with a tested restore (1C). Released once, as v0.2.0.

**Architecture:** Pure-Kotlin `:obd-core` gains the PID catalog, Mode 01 splitter with per-car learned lengths, DTC decoding, a tier scheduler, the `TripRecorder` loop (emits to a `RecordSink`), a pure `TripSummarizer`, and the pure export builders (per-second binning, per-channel stats, CSV, streaming XLSX writer, README) and backup-manifest checks. `:app` stores everything in Room (tall sample table keyed by a small channel dictionary), adds GPS, a `TripService` (foreground), an auto-start layer (activity recognition, car Bluetooth, WorkManager fallback, boot), backups, export assembly, a setup flow and Live / Trips / Settings screens. Phase 0's raw `Capture` stays as "Diagnostic capture" in Settings.

**Tech Stack:** Kotlin 2.1.21 / AGP 8.10.1 / Compose / coroutines / kotlinx-serialization / JUnit 5 (existing). New: Room 2.7.1 + KSP 2.1.21-2.0.1, WorkManager 2.10.1, `com.google.android.gms:play-services-location` 21.3.0 (activity recognition only), Apache POI `poi-ooxml` 5.4.1 as **test-only** dependency of `:obd-core` (reads back the XLSX we write). Use the nearest working versions if these don't resolve; record the change in the commit message.

**Spec:** `docs/superpowers/specs/2026-11-21-fit-obd-logger-design.md` (incl. the 2026-11-21 "Owner decisions for the v1 build" section). Real-car facts: `docs/superpowers/phase0-findings.md`. Known small issues: `docs/superpowers/phase0-followups.md`.

## Global Constraints

- Read-only toward the car: keep `ElmSession`'s guard; only modes 01, 03, 06, 07, 09, 0A plus AT/ST commands. Never clear codes.
- No fake, demo, default or estimated values in stored readings. Derived numbers exist only as summary/export columns computed from logged readings, each documented in the README; estimates carry `_est` in their key. A reading not received is absent, never a placeholder or 0. Undecodable data is stored as raw hex.
- Store SI / car-native units (km/h, °C, kPa, g/s, V, %, s, km, degrees, metres, litres). **Exports are metric** with the unit in the column name (owner decision, matches the master workbook). Screens default to US units (imperial toggle).
- Every timestamp is epoch ms UTC; every trip also stores its UTC offset (minutes) and zone id at start. Local times in exports use the trip's stored offset, never the phone's current zone (the owner drives in the US, euro area and Serbia).
- Samples are written to the database as they arrive, batched with at most 2 s buffered.
- Car: 29-bit CAN (`ATSP7`), engine ECU response header `18DAF10E`; discovery keeps the 11-bit path and Phase 0's failure-only diagnostics.
- Tier periods: FAST every round, MEDIUM every 1000 ms, SLOW every 15000 ms. Up to 6 PIDs per request when multi-PID works.
- Trip ends after 30 s of engine off (RPM 0 or missing), 30 s with no ECU answer, or a link loss not recovered within 30 s. A shorter stall does not end the trip. After a trip ends, or if the engine never starts, the app **disconnects after 3 min of engine off** so the car and the adapter can sleep.
- Every update installs over the old version: same key, higher versionCode, Room schema exported to `app/schemas/`, no destructive migrations (`fallbackToDestructiveMigration` is forbidden).
- The owner's master workbook is personal data: never commit it or any copy/extract of its values to the repo. Only its column layout is used (Task 13).
- Package `com.fitlogger.app`; core package `com.fitlogger.obd`.
- Build/verify command: `./gradlew :obd-core:test :app:testDebugUnitTest :app:assembleDebug` (SDK at `/opt/android-sdk`, `local.properties` gitignored).

## Review Focus

1. Phone killed or service stopped mid-trip → on next start the trip is closed as `interrupted`, its samples kept **and its summary computed** (Task 6 test `interruptedTripGetsSummary`).
2. Engine off for a light or a stall, restarted within 30 s; or Bluetooth drops and comes back within 30 s → still one trip (Task 4 tests `shortStallDoesNotEndTrip`, `reconnectContinuesOpenTrip`).
3. Trips recorded in different time zones (US, then Europe) → each trip's Drive ID and local times use the offset stored with that trip, not today's phone zone (Task 13 test `driveIdUsesTripOffset`).
4. Restoring a backup made by a newer app, or a damaged/truncated backup file → refused with a plain message, current data untouched (Task 15 tests `newerSchemaRefused`, `badChecksumRefused`).
5. A year of driving → the `All Readings` sheet continues on `All Readings 2` instead of exceeding Excel's 1,048,576-row limit (Task 14 test `rowLimitSplitsSheet`).

---

## File Structure

```
obd-core/src/main/kotlin/com/fitlogger/obd/
  CanFrames.kt              + reassembleAll (multi-message per header)
  Transcript.kt             JsonlTranscriptSink.close try/finally (follow-up)
  pids/PidCatalog.kt        Tier, Channel, PidDef, PidCatalog
  pids/Mode01Splitter.kt    learnLength, splitMode01
  pids/Dtc.kt               decodeDtcs
  record/Records.kt         Sample, TripEvent, OncePerTripRecord, PollStat, RecordSink, RecorderStatus, RecorderConfig
  record/TierScheduler.kt
  record/TripRecorder.kt
  record/TripSummarizer.kt  TripSummary + column docs
  export/SecondBinner.kt    one row per second
  export/ChannelStats.kt    per-trip per-channel stats (OBD Metrics sheet)
  export/Csv.kt             RFC 4180 writer
  export/XlsxWriter.kt      streaming minimal .xlsx writer
  export/WorkbookSheets.kt  OBD Vehicle Health / OBD Metrics / Trip Summary row builders, driveId
  export/Readme.kt          data dictionary (Markdown + README sheet rows)
  backup/BackupManifest.kt  manifest + validation
app/src/main/kotlin/com/fitlogger/app/
  data/Entities.kt, Daos.kt, FitDatabase.kt, RoomTripStore.kt, RoomRecordSink.kt, TripCloser.kt
  gps/GpsSampler.kt
  TripService.kt            main foreground service
  WallClock.kt              monotonic-corrected wall clock
  auto/AutoStartPolicy.kt   pure decision logic
  auto/Triggers.kt          activity-transition + car-BT + boot receivers, FallbackWorker
  backup/BackupManager.kt   create / list / restore, BackupWorker
  export/ExportManager.kt   builds workbook + zip from the DB, saves to Downloads, share sheet
  ui/LiveScreen.kt, TripsScreen.kt, SettingsScreen.kt, SetupScreen.kt, ExportScreen.kt, Units.kt
  MainActivity.kt           3-tab shell + first-run setup
```
Phase 0 `Capture.kt`, `CaptureService.kt` and the log viewer stay, reachable from Settings → "Diagnostic capture".

---

### Task 1: PID catalog and decoders

**Files:**
- Create: `obd-core/src/main/kotlin/com/fitlogger/obd/pids/PidCatalog.kt`
- Test: `obd-core/src/test/kotlin/com/fitlogger/obd/pids/PidCatalogTest.kt`

**Interfaces:**
- Produces:
  - `enum class Tier { FAST, MEDIUM, SLOW }`
  - `data class Channel(val key: String, val unit: String, val label: String)` — `key` snake_case and stable (export column names); `label` is the human name, matching the Car Scanner names the owner's workbook already uses where the reading is the same.
  - `class PidDef(val pid: Int, val tier: Tier, val channels: List<Channel>, val formula: String, val decode: ((ByteArray) -> List<Double?>)?)` — `decode` gets the PID's data bytes (no `41`/PID byte), one value per channel, `null` for an absent sensor; `decode == null` = raw only. `formula` is the README text.
  - `object PidCatalog { val all: List<PidDef>; fun get(pid: Int): PidDef?; fun tierOf(pid: Int): Tier /* unknown → MEDIUM */; fun channel(key: String): Channel? }` — `channel` also knows the non-PID channels: `adapter_voltage` (V, "OBD Module Voltage"), GPS keys from Task 7.

Entries (A, B, C… = data bytes; signed16 = two's complement of 256A+B):

| PID | channels (key, unit) | formula | tier |
|---|---|---|---|
| 01 | mil_on (bool), dtc_count (count) | A bit7; A and 0x7F | SLOW |
| 03 | fuel_system_1_status, fuel_system_2_status (code) | A; B | MEDIUM |
| 04 | engine_load (%) | A·100/255 | FAST |
| 06 | stft_b1 (%) | (A−128)·100/128 | MEDIUM |
| 07 | ltft_b1 (%) | (A−128)·100/128 | MEDIUM |
| 0B | map (kPa) | A | FAST |
| 0C | rpm (rpm) | (256A+B)/4 | FAST |
| 0D | speed (km/h) | A | FAST |
| 0E | timing_advance (deg) | A/2 − 64 | FAST |
| 11 | throttle (%) | A·100/255 | FAST |
| 13 | o2_sensors_present (bitmask) | A | SLOW |
| 15 | o2_b1s2_voltage (V), o2_b1s2_stft (%) | A/200; B=0xFF→null else (B−128)·100/128 | FAST |
| 1C | obd_standard (code) | A | SLOW |
| 1F | run_time (s) | 256A+B | SLOW |
| 21 | distance_with_mil (km) | 256A+B | SLOW |
| 23 | fuel_rail_pressure (kPa) | 10·(256A+B) | MEDIUM |
| 24 | o2_s1_lambda (ratio), o2_s1_voltage (V) | (256A+B)·2/65536; (256C+D)·8/65536 | FAST |
| 2C | egr_commanded (%) | A·100/255 | MEDIUM |
| 2D | egr_error (%) | (A−128)·100/128 | MEDIUM |
| 2E | evap_purge (%) | A·100/255 | MEDIUM |
| 2F | fuel_level (%) | A·100/255 | SLOW |
| 30 | warmups_since_clear (count) | A | SLOW |
| 31 | distance_since_clear (km) | 256A+B | SLOW |
| 32 | evap_vapor_pressure (Pa) | signed16/4 | MEDIUM |
| 33 | baro (kPa) | A | SLOW |
| 3C | catalyst_temp_b1s1 (°C) | (256A+B)/10 − 40 | MEDIUM |
| 41 | — | raw only | SLOW |
| 42 | module_voltage (V) | (256A+B)/1000 | MEDIUM |
| 43 | absolute_load (%) | (256A+B)·100/255 | FAST |
| 44 | commanded_lambda (ratio) | (256A+B)·2/65536 | FAST |
| 47 | throttle_b (%) | A·100/255 | FAST |
| 49 | pedal_d (%) | A·100/255 | FAST |
| 4A | pedal_e (%) | A·100/255 | FAST |
| 51 | fuel_type (code) | A | SLOW |
| 55 | sec_o2_stft_b1 (%) | (A−128)·100/128 (first byte only) | MEDIUM |
| 56 | sec_o2_ltft_b1 (%) | (A−128)·100/128 (first byte only) | MEDIUM |
| 66 | maf_a, maf_b (g/s) | A bit0 → (256B+C)/32; A bit1 → (256D+E)/32 | FAST |
| 67 | coolant_1, coolant_2 (°C) | A bit0 → B−40; A bit1 → C−40 | MEDIUM |
| 68 | iat_1, iat_2 (°C) | A bit0 → B−40; A bit1 → C−40 | MEDIUM |
| 6C | throttle_cmd_a (%), throttle_rel_a (%) | A bit0 → B·100/255; A bit1 → C·100/255 | FAST |
| 9F | — | raw only (format not verified) | SLOW |

Changes from the earlier 1A draft, on purpose: coolant (67) and module voltage (42) are MEDIUM because the workbook's warm-trim rule needs readings ≤ 10 s old and the warm-up time needs 1 s resolution; commanded lambda (44) is FAST because the fuel estimate uses it per MAF sample.

Labels (Car Scanner names) — use exactly: rpm "Engine RPM"; speed "Vehicle speed"; coolant_1 "Engine coolant temperature (A)"; coolant_2 "Engine coolant temperature (B)"; iat_1 "Intake air temperature B1S1"; iat_2 "Intake air temperature B1S2"; maf_a "Mass Air Flow Sensor A"; map "Intake manifold absolute pressure"; engine_load "Calculated engine load value"; absolute_load "Absolute load value"; throttle "Throttle position"; throttle_b "Absolute throttle position B"; pedal_d "Absolute pedal position D"; pedal_e "Absolute pedal position E"; throttle_cmd_a "Commanded Throttle Actuator A Control"; throttle_rel_a "Relative Throttle A Position"; stft_b1 "Short term fuel % trim - Bank 1"; ltft_b1 "Long term fuel % trim - Bank 1"; timing_advance "Timing advance"; module_voltage "Control module voltage"; adapter_voltage "OBD Module Voltage"; baro "Barometric pressure"; fuel_level "Fuel level input (%)"; catalyst_temp_b1s1 "Catalyst temperature Bank 1 Sensor 1"; evap_purge "Commanded evaporative purge"; egr_commanded "Commanded EGR duty"; egr_error "EGR error"; evap_vapor_pressure "Evap. system vapor pressure"; fuel_rail_pressure "Fuel rail press."; commanded_lambda "Fuel/Air commanded equivalence ratio"; o2_s1_lambda "Oxygen sensor 1 Wide Range Equivalence ratio"; o2_s1_voltage "Oxygen sensor 1 Wide Range Voltage"; o2_b1s2_voltage "Oxygen sensor 2 Bank 1 Voltage"; o2_b1s2_stft "Oxygen sensor 2 Bank 1 Short term fuel trim"; sec_o2_stft_b1 "Short term secondary oxygen sensor trim Bank 1"; sec_o2_ltft_b1 "Long term secondary oxygen sensor trim Bank 1"; warmups_since_clear "# warm-ups since codes cleared"; distance_since_clear "Distance traveled since codes cleared"; distance_with_mil "Distance traveled with MIL on"; gps_speed_kmh "Speed (GPS)"; gps_alt_m "Altitude (GPS)". All others: a plain English label of your choice.

- [ ] **Step 1: Write failing tests** (real values from the drive):

```kotlin
@Test fun rpmFromRealReply() = assertEquals(listOf(801.0), PidCatalog.get(0x0C)!!.decode!!(hex("0C84")))
@Test fun coolantBothSensors() = assertEquals(listOf(90.0, 86.0), PidCatalog.get(0x67)!!.decode!!(hex("03827E")))
@Test fun unsupportedSensorIsNull() = assertEquals(listOf(2.03125, null), PidCatalog.get(0x66)!!.decode!!(hex("0100410000")))
@Test fun moduleVoltage() = assertEquals(listOf(14.375), PidCatalog.get(0x42)!!.decode!!(hex("3827")))
@Test fun negativeEvapPressure() = assertEquals(listOf(-1.0), PidCatalog.get(0x32)!!.decode!!(hex("FFFC")))
@Test fun o2SecondByteFFIsNull() = assertEquals(listOf(0.5, null), PidCatalog.get(0x15)!!.decode!!(hex("64FF")))
@Test fun rawOnlyPids() { assertNull(PidCatalog.get(0x41)!!.decode); assertNull(PidCatalog.get(0x9F)!!.decode) }
@Test fun unknownPidIsMediumTier() = assertEquals(Tier.MEDIUM, PidCatalog.tierOf(0xA6))
@Test fun coolantIsMediumTier() = assertEquals(Tier.MEDIUM, PidCatalog.tierOf(0x67))
@Test fun keysUniqueAndSnakeCase() { /* all channel keys unique across catalog + non-PID channels, match ^[a-z0-9_]+$ */ }
@Test fun carScannerLabels() { assertEquals("Engine RPM", PidCatalog.channel("rpm")!!.label); assertEquals("OBD Module Voltage", PidCatalog.channel("adapter_voltage")!!.label) }
@Test fun everyPidHasFormula() { /* formula non-blank for all */ }
```

- [ ] **Step 2: Run** `./gradlew :obd-core:test --tests '*PidCatalogTest*'` — Expected: FAIL (unresolved).
- [ ] **Step 3: Implement** the table as data.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(core): PID catalog with decoders for the Fit's 40 PIDs`.

---

### Task 2: Mode 01 splitter, DTC decoding, multi-message reassembly

**Files:**
- Create: `pids/Mode01Splitter.kt`, `pids/Dtc.kt`; Modify: `CanFrames.kt`, `Transcript.kt`
- Test: `pids/Mode01SplitterTest.kt`, `pids/DtcTest.kt`, add to `CanFramesTest.kt`, `TranscriptTest.kt`

**Interfaces:**
- Produces:
  - `fun learnLength(singlePidPayload: ByteArray): Int?` — `41 PP …` → `size − 2`; null if not a `41` reply.
  - `fun splitMode01(payload: ByteArray, lengths: Map<Int, Int>): Map<Int, ByteArray>?` — walks `41 PP data PP data…`; null if any PID's length is unknown or bytes don't line up exactly (trailing bytes = misaligned).
  - `fun decodeDtcs(payload: ByteArray): List<String>?` — `43|47|4A NN (2 bytes per code)…` → `"P0301"` etc.; `0000` skipped; null if malformed. Letter from top 2 bits (P, C, B, U), digit from next 2 bits, then 3 hex digits.
  - `fun reassembleAll(frames: List<CanFrame>): Map<Int, List<ByteArray>>` — like `reassemble`, but keeps every completed message per header in arrival order (Mode 06 and Mode 09 can answer with several messages; the parked Phase 0 item).
  - `JsonlTranscriptSink.close()` closes the stream even if flush throws (follow-up).

- [ ] **Step 1: Failing tests:**

```kotlin
@Test fun realFitReplyWithOneBytePid55() {
    // Real reply to 0147494A515556: 41 47 51 49 33 4A 19 51 01 55 7E 56 80
    val lengths = mapOf(0x47 to 1, 0x49 to 1, 0x4A to 1, 0x51 to 1, 0x55 to 1, 0x56 to 1)
    val m = splitMode01(hex("41475149334A195101557E5680"), lengths)!!
    assertArrayEquals(hex("7E"), m[0x55]); assertArrayEquals(hex("80"), m[0x56])
}
@Test fun wrongLengthIsMisaligned() = assertNull(splitMode01(hex("41475149334A195101557E5680"), mapOf(0x47 to 1, 0x49 to 1, 0x4A to 1, 0x51 to 1, 0x55 to 2, 0x56 to 2)))
@Test fun unknownLengthIsNull() = assertNull(splitMode01(hex("410C0C84"), emptyMap()))
@Test fun learnFromSingle() = assertEquals(2, learnLength(hex("410C0C84")))
@Test fun noDtcs() = assertEquals(emptyList<String>(), decodeDtcs(hex("4300")))
@Test fun twoDtcs() = assertEquals(listOf("P0301", "U0100"), decodeDtcs(hex("43020301C100")))
@Test fun reassembleAllKeepsBothMessages() // two single-frame messages from 18DAF10E → list of 2 payloads, in order
@Test fun closeClosesStreamWhenFlushThrows()
```

- [ ] **Step 2: Run** — FAIL. **Step 3: Implement.** **Step 4: Run** `./gradlew :obd-core:test` — PASS.
- [ ] **Step 5: Commit** `feat(core): multi-PID splitter with learned lengths; DTC decoding; multi-message reassembly`.

---

### Task 3: Tier scheduler

**Files:** Create `record/TierScheduler.kt`; Test `record/TierSchedulerTest.kt`

**Interfaces:**
- Produces: `class TierScheduler(pids: Collection<Int>, private val mediumEveryMs: Long = 1000, private val slowEveryMs: Long = 15000)` with `fun due(nowMs: Long): List<Int>` — FAST every call; MEDIUM on the first call and then when ≥ `mediumEveryMs` since last returned; SLOW likewise. Order FAST, MEDIUM, SLOW, each ascending by PID. Tiers from `PidCatalog.tierOf`.

- [ ] **Step 1: Failing tests:** `firstCallReturnsAll`; `fastEveryCall` (calls at 0, 100, 200 → FAST every time, MEDIUM only at 0 until 1000); `slowAt15s` (SLOW at 0 and at first call ≥ 15000); `orderIsFastMediumSlow`.
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(core): time-based tier scheduler`.

---

### Task 4: Records, sink and TripRecorder

**Files:** Create `record/Records.kt`, `record/TripRecorder.kt`; Test `record/TripRecorderTest.kt` (virtual time, `FakeAdapter` with 29-bit replies as in the Phase 0 tests)

**Interfaces:**
- Consumes: `ElmSession`, `Discovery.run`, `requestHeaderCommand`, `parseCanLines`, `reassemble`, `reassembleAll`, Tasks 1–3.
- Produces (`Records.kt`):
  - `data class Sample(val tMs: Long, val source: String /* "18DAF10E", "GPS", "ADAPTER" */, val key: String, val value: Double?, val raw: String? /* hex, only when undecoded */)`
  - `data class TripEvent(val tMs: Long, val type: String, val detail: String)` — types: `connected`, `disconnected`, `trip_start`, `trip_end`, `ecu_timeout`, `multi_pid_fallback`, `unlogged_driving`, `link_lost`, `reconnect`, `idle_disconnect`, `paused`, `resumed`, `app_restart`, `note`.
  - `data class OncePerTripRecord(val tMs: Long, val kind: String /* dtc_stored, dtc_pending, dtc_permanent, readiness, mode06, mode09 */, val code: String, val value: String)`
  - `data class PollStat(val source: String, val pid: Int, val requests: Int, val answered: Int)`
  - `interface RecordSink { fun openTripStartMs(): Long?; fun tripStarted(tMs: Long, report: DiscoveryReport); fun samples(batch: List<Sample>); fun event(e: TripEvent); fun oncePerTrip(r: OncePerTripRecord); fun tripEnded(tMs: Long, reason: String, stats: List<PollStat>) }` — events between trips are allowed (no open trip).
  - `data class RecorderConfig(val engineOffEndMs: Long = 30_000, val noResponseEndMs: Long = 30_000, val idleDisconnectMs: Long = 180_000, val waitPollMs: Long = 2_000, val adapterVoltageEveryMs: Long = 15_000, val maxPidsPerRequest: Int = 6, val multiRetryAfterMs: Long = 60_000)`
  - `sealed interface RecorderStatus { Connecting; Waiting(val sinceMs: Long); Recording(val startedMs: Long, val valuesPerSec: Double, val latest: Map<String, Pair<Double, Long>> /* key → value, tMs */, val dtcs: List<String>); Ended(val reason: String, val stats: List<PollStat> = emptyList()) }`
- Produces (`TripRecorder.kt`): `object TripRecorder { fun run(transport: Transport, sink: RecordSink, transcript: TranscriptSink, clock: () -> Long, previousDistanceSinceClearKm: Double?, config: RecorderConfig = RecorderConfig()): Flow<RecorderStatus> }`. The flow completes when the connection should close; the caller closes the transport.

Behaviour:
1. Discovery (unchanged), event `connected`. Then **length learning**: one single-PID request per supported Mode 01 PID per ECU, `learnLength`; PIDs whose length can't be learned are polled singly for the whole connection.
2. **Wait for engine:** poll `010C` every `waitPollMs`. RPM > 0 → if `sink.openTripStartMs() != null` (a trip left open by a link loss) continue it with event `reconnect`; else `tripStarted` + `trip_start`. If the engine stays off for `idleDisconnectMs` since connecting or since the last trip ended → if a trip is still open (continued after a reconnect but the engine never came back), end it with reason `engine_off` at its last sample time; event `idle_disconnect`; emit `Ended("idle_disconnect")`; complete.
3. **Once-per-trip reads** (new trips only): 0101 → `readiness` records (`mil`, `dtc_count`, plus `raw`); 03/07/0A via `decodeDtcs` (one record per code, or one `none` record); Mode 06 raw per MID and Mode 09 raw per PID via `reassembleAll` (one record per message; VIN decoded).
4. **Missed driving:** first `distance_since_clear` read of a new trip, if `previousDistanceSinceClearKm != null` and new − previous ≥ 1 km → `unlogged_driving` event, detail = difference in km.
5. **Polling:** each round `TierScheduler.due(now)`; set `ATSH` explicitly whenever the target ECU changes (Phase 0 ruling); chunk ≤ `maxPidsPerRequest` when `multiPidSupported` and every PID in the chunk has a learned length; decode via `splitMode01` + catalog; undecodable or misaligned → one `Sample` with `raw` (per PID if split worked, else one per reply with key `mode01_raw`). A failed multi request is retried singly for that round; only **3 consecutive** multi failures switch the ECU to single PIDs (event `multi_pid_fallback`), and multi is tried again after `multiRetryAfterMs` (fixes the Phase 0 "one hiccup pins single" item). `ATRV` every `adapterVoltageEveryMs` → source `ADAPTER`, key `adapter_voltage`, also while waiting. Count `PollStat` per PID.
6. `sink.samples` in batches at least every 500 ms.
7. **Trip end** per Global Constraints, reasons `engine_off`, `no_response`, `stopped` (cancellation). On end: try `03` once more (tolerate failure), `tripEnded(…, stats)`, then back to step 2. Transport `IOException` → emit `Ended("link_lost", stats)` and complete **without** calling `tripEnded` (the caller decides within 30 s, Task 8). Multi-PID fallback at engine-off must not count as "no response" while single PIDs still answer.
8. Transcript: discovery and length learning only; polling traffic is not transcribed.

- [ ] **Step 1: Failing tests:**
  - `learnsLengthsThenPollsMulti` — later requests are multi-PID chunks of ≤ 6.
  - `samplesDecodedWithSourceHeader` — RPM sample `source == "18DAF10E"`, `key == "rpm"`.
  - `waitsForEngineBeforeTripStart` — RPM 0 for 10 s, then 800 → `tripStarted` once, after 10 s.
  - `shortStallDoesNotEndTrip` — RPM 0 for 20 s mid-trip, then back → no `tripEnded` in between.
  - `engineOffEndsTripAfter30s` — RPM 0 from t → `tripEnded(reason = "engine_off")` at ≥ t+30 s.
  - `disconnectsAfter3MinEngineOff` — after the trip ends, RPM stays 0 → flow emits `Ended("idle_disconnect")` and completes at ≥ end+180 s; `idle_disconnect` event.
  - `engineNeverStartsDisconnects` — RPM 0 from connect → completes at ≥ 180 s, no `tripStarted`.
  - `reconnectContinuesOpenTrip` — sink reports an open trip; RPM 800 → no `tripStarted`, event `reconnect`, samples flow.
  - `linkLossEndsFlowWithoutTripEnd` — transport throws IOException mid-trip → `Ended("link_lost")`, `tripEnded` not called.
  - `oneMultiFailureDoesNotPinSingle` — one failed multi reply then good ones → requests return to multi; 3 failures → `multi_pid_fallback` event.
  - `unloggedDrivingEvent` — previous 100.0 km, first read 112 km → event detail contains `12`.
  - `dtcRecords` — `03` → `43020301C100` gives `P0301`, `U0100`; `07` → `4700` gives one `none`.
  - `misalignedReplyStoredRaw` — a multi reply that doesn't split → samples with non-null `raw`, null `value`.
  - `pollStatsReported` — `tripEnded` gets a `PollStat` for 0x0C with `answered == requests` in a clean run.
- [ ] **Step 2–4:** FAIL → implement → PASS (`./gradlew :obd-core:test`).
- [ ] **Step 5: Commit** `feat(core): trip recorder with tiers, length learning, trip lifecycle and idle disconnect`.

---

### Task 5: Trip summarizer

**Files:** Create `record/TripSummarizer.kt`; Test `record/TripSummarizerTest.kt`

**Interfaces:**
- Produces: `data class TripSummary(val numbers: LinkedHashMap<String, Double?>, val texts: LinkedHashMap<String, String?>)` and `object TripSummarizer { val columnDocs: LinkedHashMap<String, String> /* key → unit + how computed, README text */; fun summarize(startMs: Long, endMs: Long, samples: Sequence<Sample>, once: List<OncePerTripRecord>, events: List<TripEvent>): TripSummary }`. Single pass over samples, memory independent of trip length. Absent → null, never 0 as a stand-in.

Definitions used below: *moving* = speed > 3 km/h; *idle* = rpm > 0 and speed ≤ 3; *cruise* = speed ≥ 60 km/h; *running* = rpm > 500; *warm* (the workbook's rule) = latest coolant_1 ≥ 70 °C and latest rpm > 500, both readings ≤ 10 s old at the sample's time; "min/avg/max" are plain sample statistics over all samples of that channel (no time weighting), matching how the workbook summarized Car Scanner CSVs.

`numbers` keys (metric):
`duration_s, engine_on_s (Σ intervals between consecutive rpm samples ≤ 5 s apart with rpm > 0), distance_km (∫speed dt, gaps > 5 s not integrated), gps_distance_km (haversine between GPS fixes with accuracy ≤ 30 m, gaps > 5 s skipped), moving_s, idle_s, speed_min_kmh, speed_avg_kmh, speed_moving_avg_kmh, speed_max_kmh, rpm_min, rpm_avg, rpm_max, coolant_start_c, coolant_min_c, coolant_avg_c, coolant_max_c, coolant_end_c, warmup_s (until coolant_1 ≥ 80 °C; null if never), stft_avg, ltft_avg, ltft_idle_avg, ltft_cruise_avg, warm_stft_min, warm_stft_avg, warm_stft_max, warm_ltft_min, warm_ltft_avg, warm_ltft_max, load_min, load_avg, load_max, maf_min_gs, maf_avg_gs, maf_max_gs, map_min_kpa, map_avg_kpa, map_max_kpa, throttle_min, throttle_avg, throttle_max, iat_avg_c, iat_max_c, baro_avg_kpa, module_voltage_min, module_voltage_avg, module_voltage_max, adapter_voltage_min, adapter_voltage_avg, adapter_voltage_max, adapter_voltage_before_start (last adapter_voltage before the first rpm > 0), running_voltage_min (adapter_voltage while running), running_samples_below_11v, fuel_level_start, fuel_level_end, fuel_used_est_l, economy_est_l_per_100km (null when distance_km < 0.5), catalyst_temp_max_c, dtc_count, values_per_s, gap_count (rpm gaps > 5 s), longest_gap_s`.

`fuel_used_est_l`: for each maf_a interval (≤ 5 s), fuel g/s = maf_a / (14.7 · λ) with λ = latest commanded_lambda (≤ 5 s old, else 1.0 and the interval counts toward `fuel_est_lambda_missing_s`, also a number column); when latest fuel_system_1_status == 4 and λ ≥ 1.0 the interval counts as fuel cut (0 g/s); litres = grams / 745. Documented as an estimate to be checked against the workbook's full-to-full fill-ups.

`texts` keys: `dtc_codes` (comma-separated stored/pending/permanent codes, e.g. `"P0301 (stored)"`, or `"none"`), `dtc_scan_status` (`"Full scan at trip start: stored, pending, permanent"` listing which of 03/07/0A answered; `"No scan (ECU did not answer)"`), `readiness` (raw 0101 hex), `flags` (factual, `; `-separated: `interrupted`, `short trip` (engine_on_s < 60), `N gaps > 30 s`, `unlogged driving X km before this trip`, `GPS: no fix`).

- [ ] **Step 1: Failing tests** (synthetic samples built in the test, never shipped): `distanceIntegratesSpeed` (36 km/h for 100 s at 0.5 s steps → 1.0 km ± 0.01), `gapNotIntegrated`, `warmupNullWhenNeverWarm`, `idleVsMoving`, `fuelFromMaf` (10 g/s, λ 1.0, status 2, 147 s → 0.1342 L ± 0.001), `fuelCutIsZero` (same but status 4, λ 1.0 → 0.0), `enrichmentUsesLambda` (status 4, λ 0.85, 147 s → 0.1579 L ± 0.001), `warmTrimsOnlyWhenWarm` (coolant 65 °C for t 0–9 s then 75 °C, rpm 800, stft −5 then +1 → warm_stft_avg = 1.0), `warmNeedsFreshCoolant` (coolant last read 11 s ago → sample not warm), `runningVoltage` (adapter 12.4 V at rpm 0, 14.1 and 10.8 V at rpm 800 → running_voltage_min 10.8, running_samples_below_11v 1, adapter_voltage_before_start 12.4), `economyNullUnderHalfKm`, `absentChannelIsNull`, `dtcTexts`, `everyColumnDocumented` (every key produced appears in `columnDocs`).
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(core): trip summary incl. workbook warm-trim and running-voltage rules`.

---

### Task 6: Room database, batching sink, interrupted trips

**Files:**
- Modify: `gradle/libs.versions.toml`, root and `app/build.gradle.kts` (KSP + Room, schema dir `app/schemas`)
- Create: `app/.../data/Entities.kt`, `Daos.kt`, `FitDatabase.kt`, `RoomTripStore.kt`, `RoomRecordSink.kt`, `TripCloser.kt`
- Test: `app/src/test/.../data/RoomRecordSinkTest.kt`, `TripCloserTest.kt` (JVM, against `FakeTripStore`; no Robolectric)

**Interfaces:**
- Entities (database version 1, `exportSchema = true`):
  - `TripEntity(id: Long autogen, startMs, endMs?, utcOffsetMin: Int, zoneId: String, closeReason?, vin?, protocol?, adapterId? /* STDI */, adapterFirmware? /* ATI */, supportedPids: String /* "18DAF10E:01,03,…" */, discoveryJson, appVersion, shortTrip: Boolean)`
  - `ChannelEntity(id: Int autogen, source, key, unit)` unique on `(source, key)` — samples store the small id instead of two strings (halves storage: ~117 values/s ≈ 25 MB/h otherwise).
  - `SampleEntity(tripId, tMs, channelId, value: Double?, raw: String?)`, index `(tripId, tMs)`, no autogen primary key column beyond Room's required one (use `rowid`-style `id: Long autogen`).
  - `EventEntity(id, tripId: Long?, tMs, type, detail)`, `OncePerTripEntity(id, tripId, tMs, kind, code, value)`, `PollStatEntity(tripId, source, pid, requests, answered)`, `SummaryEntity(tripId PK, json)` (both maps as JSON so new columns need no migration), `OdometerEntity(id, tMs, utcOffsetMin, km: Double, enteredUnit: String /* "km" | "mi" */)`.
- `interface TripStore { fun openTrip(startMs: Long, utcOffsetMin: Int, zoneId: String, report: DiscoveryReport, appVersion: String): Long; fun openTripIds(): List<Long>; fun insertSamples(tripId: Long, samples: List<Sample>); fun insertEvent(tripId: Long?, e: TripEvent); fun insertOnce(tripId: Long, r: OncePerTripRecord); fun samples(tripId: Long): Sequence<Sample>; fun once(tripId: Long): List<OncePerTripRecord>; fun events(tripId: Long): List<TripEvent>; fun lastSampleMs(tripId: Long): Long?; fun closeTrip(tripId: Long, endMs: Long, reason: String, summary: TripSummary, stats: List<PollStat>, shortTrip: Boolean); fun lastDistanceSinceClearKm(): Double?; fun addOdometer(tMs: Long, utcOffsetMin: Int, km: Double, unit: String) }` with `RoomTripStore(db)`. `samples` pages by `tMs` (e.g. 5,000 rows per query) so a long trip never loads at once.
- `class RoomRecordSink(store: TripStore, clock: () -> Long, zone: () -> ZoneId, appVersion: String, flushEveryMs: Long = 2000) : RecordSink, AutoCloseable` — buffers samples, flushes on interval, on `tripEnded` and `close()`; on `tripEnded` computes the summary by streaming the trip's samples from the store. Also `fun gpsSamples(batch: List<Sample>)` (dropped when no trip is open).
- `object TripCloser { fun closeInterrupted(store: TripStore): Int }` — every open trip: end = its last sample time (or start if none), reason `interrupted`, summary computed (flags include `interrupted`), event `app_restart`.

- [ ] **Step 1: Failing tests** against `FakeTripStore`: `flushesWithin2s`, `flushesOnTripEnd`, `summaryWrittenOnTripEnd`, `openTripClosedAsInterrupted` (reason `interrupted`, samples kept), `interruptedTripGetsSummary` (summary has `distance_km` from the kept samples and `flags` contains `interrupted`), `gpsDroppedWithoutOpenTrip`, `tripStoresOffsetAndZone` (zone `Europe/Belgrade` in November → `utcOffsetMin == 60`).
- [ ] **Step 2–4:** FAIL → implement → PASS (`./gradlew :app:testDebugUnitTest :app:assembleDebug`); confirm `app/schemas/com.fitlogger.app.data.FitDatabase/1.json` exists and is committed.
- [ ] **Step 5: Commit** `feat(app): Room storage with channel dictionary, batching sink and interrupted-trip close`.

---

### Task 7: GPS sampler and wall clock

**Files:** Create `app/.../gps/GpsSampler.kt`, `app/.../WallClock.kt`; Tests `gps/GpsSamplerTest.kt`, `WallClockTest.kt`; Modify manifest (`ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, `FOREGROUND_SERVICE_LOCATION`)

**Interfaces:**
- `fun locationToSamples(tMs: Long, lat: Double, lon: Double, altM: Double?, speedMps: Float?, bearingDeg: Float?, accuracyM: Float?): List<Sample>` — keys `gps_lat, gps_lon, gps_alt_m, gps_speed_kmh, gps_bearing_deg, gps_accuracy_m`, source `GPS`, absent fields omitted. Register these keys in `PidCatalog.channel` (Task 1 already reserved them) with units `deg, deg, m, km/h, deg, m`.
- `class GpsSampler(context: Context, onSamples: (List<Sample>) -> Unit) { fun start(); fun stop() }` — `LocationManager.GPS_PROVIDER`, 1000 ms; sample time = the fix's own time (`Location.time`).
- `class WallClock(private val wallAtStart: Long, private val elapsedAtStart: Long, private val elapsed: () -> Long) { fun now(): Long }` = `wallAtStart + (elapsed() − elapsedAtStart)` — the spec's "monotonic-corrected wall clock" (a phone clock jump mid-trip doesn't break ordering).
- [ ] **Step 1: Failing tests:** `convertsSpeedToKmh` (10 m/s → 36.0), `omitsMissingFields`, `noFixNoSamples` (fake location source never calls back → `onSamples` never called), `wallClockIgnoresWallJumps`.
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(app): GPS samples and monotonic wall clock`.

---

### Task 8: Trip service

**Files:** Create `app/.../TripService.kt`; Modify `AndroidManifest.xml`, `BluetoothSppTransport.kt`, `CaptureService.kt` (diagnostic only, behaviour unchanged)

**Interfaces:**
- Consumes: `BluetoothSppTransport`, `TripRecorder.run`, `RoomRecordSink`, `TripCloser`, `GpsSampler`, `WallClock`, `RoomTripStore`.
- Produces: `TripService` — foreground service, type `connectedDevice`, plus `location` only when location permission is granted (background location when started from the background). Intent actions (constants in `companion object`): `ACTION_PROBE` (extra `windowMs`, `intervalMs`: try to connect to the MX+ every `intervalMs` until connected or `windowMs` passes), `ACTION_START_NOW` (manual: connect now, probe 10 min), `ACTION_PAUSE`, `ACTION_RESUME`, `ACTION_STOP`. `companion object { val status: StateFlow<ServiceState> }` where `ServiceState(recorder: RecorderStatus?, probing: Boolean, paused: Boolean, lastError: String?)`.

Behaviour:
- On every start: `TripCloser.closeInterrupted(store)` once per process.
- Connect → run the recorder with `previousDistanceSinceClearKm = store.lastDistanceSinceClearKm()`; GPS on only while `Recording`.
- On `Ended("link_lost")` with an open trip: event `link_lost`, retry connecting every 5 s for 30 s; success → run the recorder again (it continues the open trip); failure → `sink.tripEnded(store.lastSampleMs(tripId) ?: lossMs, "link_lost", ended.stats)`.
- When the recorder completes (`idle_disconnect`), close the transport, stop GPS, stop the foreground service (back to waiting; Task 9 triggers start it again).
- `ACTION_PAUSE`: event `paused`, end the open trip with reason `paused`, close the transport, stop; Task 9's policy decides when auto-start resumes. Notification actions: **Start logging now** (when not connected), **Pause logging** (when connected).
- Notification text: "Looking for adapter" / "Waiting for engine" / "Recording — 14 min, 112 values/s" / "Paused". Build the notification channel once; reuse the PendingIntents.
- Phase 0 follow-ups fixed here: one coroutine job per service instance guarded by a state machine (no lost START after STOP, no old job overwriting new status); wake lock `setReferenceCounted(false)` and `@Volatile`, released once; `startForeground` is always called before any early return; `notify`/`stopForeground` wrapped in `runCatching`.
- `BluetoothSppTransport`: listen for `ACTION_ACL_DISCONNECTED` of the adapter's address and close the socket so reads fail fast (follow-up), instead of waiting 30 s of silence.

- [ ] **Step 1: Implement.** **Step 2:** `./gradlew :app:assembleDebug` passes. **Step 3: Commit** `feat(app): trip service with reconnect window, pause and Phase 0 service fixes`.

---

### Task 9: Hands-free start (1B)

**Files:** Create `app/.../auto/AutoStartPolicy.kt`, `app/.../auto/Triggers.kt`; Test `app/src/test/.../auto/AutoStartPolicyTest.kt`; Modify manifest (`ACTIVITY_RECOGNITION`, `RECEIVE_BOOT_COMPLETED`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, receivers), `libs.versions.toml`/`app/build.gradle.kts` (WorkManager, play-services-location)

**Interfaces:**
- `sealed interface Trigger { InVehicleEnter; InVehicleExit; CarBtConnected; CarBtDisconnected; Periodic; Boot; Pause; Resume; AdapterConnected; RecorderIdle }`
- `sealed interface Decision { data class Probe(val windowMs: Long, val intervalMs: Long) : Decision; data object SingleAttempt : Decision; data object StopProbe : Decision; data object Ignore : Decision }`
- `class AutoStartPolicy(private val clock: () -> Long) { fun on(t: Trigger): Decision }` with these rules (state kept inside; persisted by the caller as a small JSON in SharedPreferences):
  - `InVehicleEnter` or `CarBtConnected` → `Probe(15 min, 20 s)`.
  - `InVehicleExit` or `CarBtDisconnected` while probing and not connected → `StopProbe`.
  - `Periodic` (WorkManager, every 15 min, the minimum) → `SingleAttempt` unless probing, connected, or an attempt happened < 10 min ago → `Ignore`.
  - `Pause` → paused; while paused every trigger → `Ignore` until `Resume`, `InVehicleExit`, `CarBtDisconnected`, or 4 h passed (pause lasts "until the next trip").
  - `Boot` → re-register triggers; `Ignore` for connection.
- `Triggers.kt`: `ActivityTransitionReceiver` (IN_VEHICLE ENTER/EXIT via `ActivityRecognition.getClient(...).requestActivityTransitionUpdates`, mutable PendingIntent), `CarBluetoothReceiver` (`ACTION_ACL_CONNECTED/DISCONNECTED` filtered to the car audio device chosen in Settings; optional), `BootReceiver`, `FallbackWorker` (periodic 15 min), and `fun registerAll(context)`. Each receiver feeds `AutoStartPolicy` and turns `Probe`/`SingleAttempt` into a `TripService` start (`ACTION_PROBE`; single attempt = `windowMs` 0). Starting a foreground service from the background relies on the battery-optimization exemption (Task 10 setup asks for it); if the start is refused, log an event `note` "auto-start blocked: <reason>" and show it on the Live screen.
- [ ] **Step 1: Failing tests:** `inVehicleStartsProbe`, `exitStopsProbe`, `periodicSkippedWhileProbing`, `periodicRateLimited10min`, `pauseIgnoresTriggers`, `pauseEndsOnExit`, `pauseEndsAfter4h`, `carBtStartsProbe`.
- [ ] **Step 2–4:** FAIL → implement → PASS; `./gradlew :app:assembleDebug`.
- [ ] **Step 5: Commit** `feat(app): hands-free start via activity recognition, car Bluetooth and fallback worker`.

---

### Task 10: Setup flow and Settings screen

**Files:** Create `ui/SetupScreen.kt`, `ui/SettingsScreen.kt`; Modify `MainActivity.kt`

**Interfaces:**
- Setup (first run, and from Settings → "Setup and permissions"): one screen per step, each with a plain-language reason and one button: Bluetooth (nearby devices) → pick the MX+ from paired devices → Notifications → Location "While using the app", then "Allow all the time" (explain: needed so trips started automatically get GPS) → Physical activity (detects driving) → Battery: "Unrestricted" via `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (explain: needed to start by itself) → optional: pick the car's Bluetooth audio device. Each step shows ✓ when granted; skipped steps listed with what won't work.
- Settings: adapter picker (moved from the Phase 0 screen), car Bluetooth device (optional), imperial/metric display toggle (default imperial), odometer entry unit (km default, mi), "Setup and permissions", "Backups" (Task 15 UI), "Diagnostic capture" (opens the Phase 0 screen), "Delete all data" (type DELETE to confirm; also deletes backups only if a second checkbox is ticked).
- [ ] **Step 1: Implement.** **Step 2:** `./gradlew :app:assembleDebug`. **Step 3: Commit** `feat(app): setup walkthrough and settings`.

---

### Task 11: Live and Trips screens, units, odometer entry

**Files:** Create `ui/LiveScreen.kt`, `ui/TripsScreen.kt`, `ui/Units.kt`; Modify `MainActivity.kt` (bottom navigation Live / Trips / Settings); Test `app/src/test/.../ui/UnitsTest.kt`

**Interfaces:**
- `object Units { fun display(key: String, siValue: Double, imperial: Boolean): String }` — km/h→mph, °C→°F, km→mi, kPa→psi, L→gal, L/100 km→mpg (US), others unchanged; 1 decimal, except rpm and percentages with 0. Unit from `PidCatalog.channel(key)` or the summary column's unit.
- Live (dark, large text, nothing needed while driving): status line (Looking for adapter / Waiting for engine / Recording + duration + values/s / Paused / Ended: reason), key readings (speed, rpm, coolant_1, stft_b1, ltft_b1, module_voltage), active DTCs or "No trouble codes", then every latest value with its age in seconds; buttons **Start logging now** / **Pause logging**; a warning line when auto-start is blocked (missing permission or battery exemption) with a "Fix" button to Setup; **Odometer now** box: number + Save, stored with time and offset via `TripStore.addOdometer` (owner-entered, never guessed).
- Trips: newest first — local date/time (trip's offset), duration, distance, economy (est.), DTC flag, short/interrupted flags; tap → summary table (every summary column, display units, docs from `columnDocs` on long-press); Export button (Task 14).
- [ ] **Step 1: Failing `UnitsTest`:** `mph` (100 km/h → "62.1 mph"), `fahrenheit` (90 °C → "194.0 °F"), `mpg` (5.0 L/100 km → "47.0 mpg"), `rpmNoDecimals` (801.25 → "801 rpm").
- [ ] **Step 2–4:** FAIL → implement → PASS; `./gradlew :app:assembleDebug`.
- [ ] **Step 5: Commit** `feat(app): live and trips screens, units, odometer entry`.

---

### Task 12: Streaming XLSX writer and CSV

**Files:** Create `obd-core/.../export/XlsxWriter.kt`, `export/Csv.kt`; Tests `export/XlsxWriterTest.kt` (reads back with Apache POI, test dependency only), `export/CsvTest.kt`; Modify `obd-core/build.gradle.kts`, `libs.versions.toml`

**Interfaces:**
- `class ExcelDateTime(val epochMs: Long, val utcOffsetMin: Int)` and `class ExcelDate(val epochMs: Long, val utcOffsetMin: Int)` — written as numeric Excel serials (local time) with styles `yyyy-mm-dd hh:mm:ss` / `yyyy-mm-dd`, so they behave like the workbook's numeric dates.
- `class XlsxWriter(out: OutputStream) : AutoCloseable { fun sheet(name: String, header: List<String>, rows: Sequence<List<Any?>>, maxRows: Int = 1_048_575): List<String> /* sheet names written, "Name", "Name 2", … */ ; override fun close() }` — writes the zip entries directly (`[Content_Types].xml`, `_rels/.rels`, `xl/workbook.xml`, `xl/_rels/workbook.xml.rels`, `xl/styles.xml`, `xl/worksheets/sheetN.xml`), streaming rows (memory independent of row count). Cells: `Number` → numeric, `String` → `inlineStr` (text is never evaluated as a formula), `Boolean`, the two date types, `null` → no cell. Header row bold and frozen. Sheet names ≤ 31 chars with `[]:*?/\` replaced. XML-escape text and drop characters illegal in XML 1.0.
- `object Csv { fun line(values: List<Any?>): String }` — RFC 4180 (quote when containing `,` `"` CR LF, double quotes), numbers via `toString` without exponent, text starting with `= + - @` prefixed with `'` (numbers are never prefixed), `null` → empty. Files are UTF-8 with CRLF line ends.
- [ ] **Step 1: Failing tests:** `poiReadsSheetsAndValues` (two sheets, a number, a text, an empty cell, a date → POI reads the same values; date cell is numeric with a date format), `rowLimitSplitsSheet` (`maxRows = 3`, 7 rows → sheets `Data`, `Data 2`, `Data 3`, each with header), `illegalXmlCharsDropped`, `sheetNameSanitized`, `csvQuotes`, `csvFormulaTextEscaped` (`"=SUM(A1)"` → `'=SUM(A1)`), `csvNegativeNumberNotEscaped` (`-3.5` → `-3.5`).
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(core): streaming xlsx writer and RFC 4180 csv`.

---

### Task 13: Workbook-matching sheets, per-second readings, channel stats, README

**Files:** Create `export/SecondBinner.kt`, `export/ChannelStats.kt`, `export/WorkbookSheets.kt`, `export/Readme.kt`; Tests for each

**Interfaces:**
- `data class OdometerReading(val tMs: Long, val utcOffsetMin: Int, val km: Double, val enteredUnit: String)`
- `data class TripMeta(val tripId: Long, val startMs: Long, val endMs: Long, val utcOffsetMin: Int, val closeReason: String, val startOdometerKm: Double?, val endOdometerKm: Double?, val sourceFile: String)`
- `fun driveId(startMs: Long, utcOffsetMin: Int): String` → `"yyyy-MM-dd HH-mm-ss"` local, e.g. start `2026-11-08T05:38:08Z`, offset +60 → `"2026-11-08 06-38-08"` (the workbook's Drive ID format).
- `object SecondBinner { fun bins(samples: Sequence<Sample> /* time-ordered */, keys: List<String>): Sequence<Pair<Long /* second start ms */, Map<String, Double>>> }` — numeric samples averaged within each UTC second; a key with no reading that second is absent (empty cell); seconds with no reading at all are skipped.
- `data class ChannelStat(val key: String, val count: Int, val min: Double, val avg: Double, val max: Double, val first: Double, val last: Double, val coverage: Double /* (last t − first t)/(end − start) */, val largestGapS: Double)` and `object ChannelStats { fun compute(samples: Sequence<Sample>, startMs: Long, endMs: Long): List<ChannelStat> }`.
- `object WorkbookSheets`:
  - `val healthHeader: List<String>` — exactly the owner's "OBD Vehicle Health" A–AX labels in order: `Drive ID, Date, Start odometer km, End odometer km, Session elapsed min, Trip distance km, Coolant min C, Coolant avg C, Coolant max C, CVT min C, CVT avg C, CVT max C, RPM min, RPM avg, RPM max, Speed min km/h, Speed avg km/h, Speed max km/h, OBD voltage min, OBD voltage avg, OBD voltage max, Running voltage min, Running samples <11V, Warm STFT min %, Warm STFT avg %, Warm STFT max %, Warm LTFT min %, Warm LTFT avg %, Warm LTFT max %, Steady TC gap min rpm, Steady TC gap avg rpm, Steady TC gap max rpm, TC gap sample count, Distance method, Assessment, Flags / anomalies, Canonical source, DTC scan status, MAF min g/s, MAF avg g/s, MAF max g/s, MAP min kPa, MAP avg kPa, MAP max kPa, Load min %, Load avg %, Load max %, Throttle min %, Throttle avg %, Throttle max %`.
  - `fun healthRow(meta: TripMeta, s: TripSummary): List<Any?>` — Date = `ExcelDate`; elapsed min = duration_s/60; distance = distance_km; coolant = coolant_min/avg/max_c; **CVT and TC columns empty** (Phase 2); RPM, speed; OBD voltage = adapter_voltage min/avg/max (ATRV, same as Car Scanner's "OBD Module Voltage"); running voltage = running_voltage_min, running_samples_below_11v; warm STFT/LTFT; Distance method = `"Speed integration (PID 0D), gaps > 5 s excluded"`; Assessment empty (the app does not interpret); Flags = `texts["flags"]`; Canonical source = `meta.sourceFile`; DTC scan status = `texts["dtc_scan_status"]` + codes; MAF/MAP/load/throttle min/avg/max.
  - `val metricsHeader` = the owner's "OBD Metrics" A–O labels: `Drive ID, PID, Source unit, Sample count, Raw minimum, Raw average, Raw maximum, First value, Last value, Time-span coverage, Largest gap sec, Normalized minimum, Normalized average, Normalized maximum, Normalization`; `fun metricsRows(meta: TripMeta, stats: List<ChannelStat>): List<List<Any?>>` — PID = channel label, unit = channel unit; normalized = raw; Normalization = `"None (metric source)"`.
  - `fun summaryHeader(): List<String>` / `fun summaryRow(meta, s)` — `trip_id, drive_id, start_local, end_local, utc_offset_min, close_reason, start_odometer_km, end_odometer_km`, then every `numbers` key with unit suffix (`distance_km`, `coolant_max_c`, …) and every `texts` key.
  - `fun odometerFor(tripStartMs: Long, tripEndMs: Long, readings: List<OdometerReading>): Pair<Double?, Double?>` — start = latest reading within 15 min before start (or during the first 5 min); end = earliest reading within 15 min after end. Otherwise null. Never extrapolated.
- `object Readme { fun markdown(appVersion: String, exportedAtUtc: String, rangeText: String): String; fun sheetRows(...): List<List<String>> }` — car/adapter facts, every channel (key, label, unit, PID, tier and expected rate, formula), every summary column (`TripSummarizer.columnDocs`), the per-second averaging rule, gaps = empty cells, units metric, timestamps (UTC and the trip's local offset), the workbook-matching sheets and which columns are blank until Phase 2, the fuel estimate method and that it should be checked against full-to-full fill-ups, odometer = owner-entered only.
- [ ] **Step 1: Failing tests:** `driveIdUsesTripOffset` (same instant, offset −300 vs +60 → `"2026-11-08 00-38-08"` vs `"2026-11-08 06-38-08"`), `binsAverageWithinSecond` (rpm 800 at .100, 900 at .600 → 850), `emptySecondIsAbsent`, `statsLargestGap`, `healthHeaderHas50Columns` and `healthHeaderMatchesWorkbook` (first `"Drive ID"`, index 33 `"Distance method"`, last `"Throttle max %"`), `cvtColumnsEmpty`, `odometerOnlyFromNearbyReadings` (reading 2 h before → null), `readmeListsEveryChannelAndColumn`.
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(core): workbook-matching sheets, per-second readings, channel stats, README`.

---

### Task 14: Export assembly and Export screen (1C)

**Files:** Create `app/.../export/ExportManager.kt`, `ui/ExportScreen.kt`; Test `app/src/test/.../export/ExportManagerTest.kt` (against `FakeTripStore` + an in-memory output)

**Interfaces:**
- `class ExportManager(store: ExportSource, appVersion: String, clock: () -> Long)` where `data class TripInfo(val tripId: Long, val startMs: Long, val endMs: Long, val utcOffsetMin: Int, val closeReason: String)` and `interface ExportSource { fun trips(fromMs: Long, toMs: Long): List<TripInfo> /* closed trips starting in range */; fun samples(tripId: Long): Sequence<Sample>; fun once(tripId: Long): List<OncePerTripRecord>; fun events(fromMs: Long, toMs: Long): List<Pair<Long?, TripEvent>> /* tripId or null */; fun summary(tripId: Long): TripSummary?; fun odometer(): List<OdometerReading> }` (implemented by `RoomTripStore`). `ExportManager` builds each `TripMeta` (odometer via `WorkbookSheets.odometerFor`, `sourceFile` = the per-trip CSV name).
  - `fun writeWorkbook(out: OutputStream, fromMs: Long, toMs: Long)` — sheets in order: `README`, `Trip Summary`, `OBD Vehicle Health`, `OBD Metrics`, `All Readings` (columns `trip_id, drive_id, time_local` (`ExcelDateTime`), then one column per channel `key (unit)` incl. GPS, per-second rows; splits as `All Readings 2`…), `Codes & Tests`, `Events`, `Odometer` (`time_local, odometer_km, entered_unit` — owner-entered readings for the workbook's Settings B18/B19).
  - `fun writeZip(out: OutputStream, fromMs: Long, toMs: Long, includeDb: File?)` — `fit-logger.xlsx` (above), `trips_summary.csv`, `trips/<drive_id>_<trip_id>.csv` (every reading at full rate: `time_utc, time_local, source, key, label, value, unit, raw`), `codes_and_tests.csv`, `events.csv`, `odometer.csv`, `README.md`, optional `fit.db` (a `VACUUM INTO` copy from Task 15).
  - `fun monthRanges(fromMs: Long, toMs: Long, zone: ZoneId): List<Pair<Long, Long>>` for "one workbook per month".
- Export screen (from Trips): range = All / Last 30 days / a month; buttons **Excel workbook** and **Full zip**; option "One workbook per month" (offered automatically when the range's estimated `All Readings` rows exceed 1,000,000); progress; result saved to `Download/FitLogger/exports/` via MediaStore (owner copies by USB) **and** offered through the share sheet. Runs off the main thread; cancellable.
- [ ] **Step 1: Failing tests:** `workbookHasAllSheets` (POI: sheet names in order), `zipHasAllFiles`, `perTripCsvFullRate` (10 samples in → 10 rows out, no averaging), `rangeFiltersTrips`, `monthRangesSplitAtLocalMonth`.
- [ ] **Step 2–4:** FAIL → implement → PASS; `./gradlew :app:assembleDebug`.
- [ ] **Step 5: Commit** `feat(app): one-button Excel and zip exports`.

---

### Task 15: Automatic backups with restore (1C)

**Files:** Create `obd-core/.../backup/BackupManifest.kt`, `app/.../backup/BackupManager.kt`; Tests `obd-core/.../backup/BackupManifestTest.kt`, `app/src/test/.../backup/BackupRetentionTest.kt`

**Interfaces:**
- `@Serializable data class BackupManifest(val formatVersion: Int = 1, val schemaVersion: Int, val appVersion: String, val createdUtc: String, val dbBytes: Long, val dbSha256: String)`; `sealed interface BackupVerdict { Ok; UnknownFormat; NewerSchema(val backup: Int, val current: Int); BadChecksum; Truncated }`; `object BackupCheck { fun validate(m: BackupManifest, actualBytes: Long, actualSha256: String, currentSchema: Int): BackupVerdict }`.
- Backup file `fitlogger-backup-<yyyyMMdd-HHmmss>.zip` = `manifest.json` + `fit.db`, the db made with SQLite `VACUUM INTO` (consistent snapshot while the app runs). Saved in `Download/FitLogger/backups/` via MediaStore.
- `class BackupManager(context, db)`: `fun backupNow(): Result<Uri>`; `fun list(): List<BackupInfo>`; `fun restore(uri: Uri): BackupVerdict` — copy to a staging file, validate manifest + checksum, `PRAGMA integrity_check` on the staging db, then close Room, keep the current db as `fit.db.before-restore`, move staging into place, restart the app process; Room migrates an older schema on open. Never touches the current db unless every check passed. `fun prune(keep: List<BackupInfo>): List<BackupInfo>` — keep the 7 newest plus the newest of each of the last 12 months.
- `BackupWorker` — WorkManager periodic 24 h, constraint battery not low; skipped if no trip ended since the last backup. Settings → Backups: last backup time, **Back up now**, **Restore from backup…** (system file picker), list of backups. First run with an empty database also offers "Restore from backup".
- [ ] **Step 1: Failing tests:** `okWhenMatching`, `newerSchemaRefused`, `badChecksumRefused`, `truncatedRefused`, `unknownFormatRefused`, `pruneKeeps7PlusMonthly`.
- [ ] **Step 2–4:** FAIL → implement → PASS; `./gradlew :app:assembleDebug`.
- [ ] **Step 5: Commit** `feat(app): automatic backups with validated restore`.

---

### Task 16: Docs, release 0.2.0 and owner test

- [ ] Update `docs/HANDOFF.md` (state = v0.2.0 built; next = owner test, then warnings / weather / tags) and `docs/superpowers/phase0-followups.md` (mark the items fixed in Tasks 2, 4, 8).
- [ ] Full verification: `./gradlew :obd-core:test :app:testDebugUnitTest :app:assembleDebug` — all green; report counts.
- [ ] Build signed `0.2.0` (versionCode 200) as in Phase 0; the owner creates release `v0.2.0` in the GitHub web UI (tag pushes are blocked from the session).
- [ ] Owner checklist (plain language, in the chat):
  1. Before updating: in v0.1.4 tap "Save logs to Downloads" (safety copy). Install v0.2.0 over 0.1.4 — no uninstall.
  2. Follow the setup screens: Nearby devices, pick OBDLink MX+, Notifications, Location → "Allow all the time", Physical activity, Battery → "Unrestricted"; optionally pick the car's Bluetooth.
  3. Get in, start the engine, **don't touch the phone**. Within about a minute the notification should say "Recording". If not after 3 minutes, tap **Start logging now** and tell me.
  4. Drive 20+ min; include an engine-off stop of under 30 s (should stay one trip).
  5. Park, switch off. After about 30 s the trip ends; about 3 min later the notification goes away.
  6. Trips: the trip shows sensible distance, speed, economy (est.). Type the odometer into **Odometer now** at least once near a fill-up.
  7. Next day: Settings → Battery usage for Fit Logger while waiting (photo). Trips → Export → **Excel workbook**, copy `Download/FitLogger/exports/` to the computer and upload it here with a photo of a trip summary.
  8. Settings → Backups: confirm a backup exists in `Download/FitLogger/backups/`.
