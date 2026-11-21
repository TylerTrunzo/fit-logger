# Phase 1A: Trip Recording Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Turn the Phase 0 capture app into a real logger: decoded readings polled in speed tiers, phone GPS, trips with automatic start/end and summaries, all saved to an on-phone database, with Live / Trips / Settings screens. Started manually in this phase.

**Architecture:** Pure-Kotlin `:obd-core` gains a PID catalog with decoders, a Mode 01 reply splitter that uses per-car learned PID lengths, a time-based tier scheduler, a `TripRecorder` loop that emits decoded samples and events to a `RecordSink`, and a pure `TripSummarizer`. The `:app` module stores everything in Room (tall sample table), adds a GPS sampler, replaces the capture service with a trip service, and adds the three screens. Phase 0's raw `Capture` stays as an optional "diagnostic capture" from Settings.

**Tech Stack:** Existing Kotlin 2.1.21 / AGP 8.10.1 / Compose / coroutines / kotlinx-serialization / JUnit 5. New: Room 2.7.1 with KSP 2.1.21-2.0.1 (use nearest working pair if these don't resolve). GPS via the platform `LocationManager` (no Play Services in this phase).

**Spec:** `docs/superpowers/specs/2026-11-21-fit-obd-logger-design.md` (Goals 1–7, Data model, Trip lifecycle, Trip summary, Screens). Real-car facts: `docs/superpowers/phase0-findings.md`.

**Follow-on plans (not in this one):** 1B hands-free start/stop (background triggers, boot, battery, "Start logging now", "Pause logging"); 1C exports (single Excel workbook, full zip, README data dictionary).

## Global Constraints

- Read-only toward the car: keep `ElmSession`'s guard; only modes 01, 03, 06, 07, 09, 0A plus AT/ST commands.
- No fake, demo, default or estimated values in stored data. The only derived numbers are trip-summary columns computed from logged readings (e.g. fuel used from MAF at stoichiometric 14.7:1 and 745 g/L), and the README in 1C documents each formula. A reading that was not received is absent, never a placeholder. Undecodable data is stored as raw hex.
- Store values in SI / car-native units (km/h, °C, kPa, g/s, V, %, s, km, degrees, metres); convert to US units only for display.
- Samples are written to the database as they arrive, batched with at most 2 s buffered.
- The car is 29-bit CAN (`ATSP7`), engine ECU response header `18DAF10E`; discovery must keep the 11-bit path and the failure-only diagnostics from Phase 0.
- Tier periods (start values, from the spec; may be tuned later): FAST every round, MEDIUM every 1000 ms, SLOW every 15000 ms. Up to 6 PIDs per request when multi-PID works.
- Trip ends after 30 s of engine off (RPM 0 or missing) or 30 s with no ECU answer, or link loss not recovered within 30 s. A shorter stall does not end the trip.
- Package `com.fitlogger.app`; core package `com.fitlogger.obd`.

## Review Focus

1. A Mode 01 multi-PID reply where the car's data length for a PID differs from the J1979 table (real case: PIDs 55 and 56 return 1 byte, not 2) → splitter uses lengths learned from single-PID replies; a misaligned reply is stored raw, never decoded wrongly (Task 2 test `realFitReplyWithOneBytePid55`).
2. A sensor the car reports as "not present" in a multi-sensor PID (PIDs 66/67/68/6C support bits) → that channel is absent, not 0 (Task 1 test `unsupportedSensorIsNull`).
3. Engine switched off mid-trip, then restarted within 30 s (stop at a light, stall) → same trip continues (Task 4 test `shortStallDoesNotEndTrip`).
4. Phone killed or service stopped mid-trip → trip row is closed later with close reason "interrupted" on next app start, and its samples are kept (Task 6 test `openTripClosedAsInterrupted`).
5. GPS has no fix (in a garage, first minutes without cellular assistance) → no GPS samples and no fake positions; trip still records (Task 7 test `noFixNoSamples`).

---

## File Structure

```
obd-core/src/main/kotlin/com/fitlogger/obd/
  pids/PidCatalog.kt        Tier, Channel, PidDef, PidCatalog (decoders)
  pids/Mode01Splitter.kt    split multi-PID payloads using learned lengths
  pids/Dtc.kt               decode Mode 03/07/0A payloads to codes like P0301
  record/Records.kt         Sample, TripEvent, OncePerTripRecord, RecordSink
  record/TierScheduler.kt   which PIDs are due this round
  record/TripRecorder.kt    the recording loop (uses Discovery, ElmSession)
  record/TripSummarizer.kt  pure summary computation
app/src/main/kotlin/com/fitlogger/app/
  data/Entities.kt, data/Daos.kt, data/FitDatabase.kt
  data/RoomRecordSink.kt    batching sink → Room
  gps/GpsSampler.kt
  TripService.kt            replaces CaptureService as the main service
  ui/LiveScreen.kt, ui/TripsScreen.kt, ui/SettingsScreen.kt, ui/Units.kt
  MainActivity.kt           becomes a 3-tab shell
```
Phase 0 `Capture.kt`, `CaptureService.kt` and the log viewer stay, reachable only from Settings → "Diagnostic capture".

---

### Task 1: PID catalog and decoders

**Files:**
- Create: `obd-core/src/main/kotlin/com/fitlogger/obd/pids/PidCatalog.kt`
- Test: `obd-core/src/test/kotlin/com/fitlogger/obd/pids/PidCatalogTest.kt`

**Interfaces:**
- Produces:
  - `enum class Tier { FAST, MEDIUM, SLOW }`
  - `data class Channel(val key: String, val unit: String)` — `key` is snake_case and stable (it becomes a column name later).
  - `class PidDef(val pid: Int, val tier: Tier, val channels: List<Channel>, val decode: ((ByteArray) -> List<Double?>)?)` — `decode` receives the PID's data bytes (no mode/PID byte) and returns one value per channel, `null` for an absent sensor; `decode == null` means raw-only.
  - `object PidCatalog { fun get(pid: Int): PidDef?; fun tierOf(pid: Int): Tier /* unknown → MEDIUM */ }`

Entries (A, B, C… are data bytes; signed16 = two's complement of 256A+B). Tiers per spec:

| PID | channels (key, unit) | formula | tier |
|---|---|---|---|
| 01 | mil_on (bool 0/1), dtc_count (count) | A bit7; A and 0x7F | SLOW |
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
| 42 | module_voltage (V) | (256A+B)/1000 | SLOW |
| 43 | absolute_load (%) | (256A+B)·100/255 | FAST |
| 44 | commanded_lambda (ratio) | (256A+B)·2/65536 | MEDIUM |
| 47 | throttle_b (%) | A·100/255 | FAST |
| 49 | pedal_d (%) | A·100/255 | FAST |
| 4A | pedal_e (%) | A·100/255 | FAST |
| 51 | fuel_type (code) | A | SLOW |
| 55 | sec_o2_stft_b1 (%) | (A−128)·100/128 (first byte only) | MEDIUM |
| 56 | sec_o2_ltft_b1 (%) | (A−128)·100/128 (first byte only) | MEDIUM |
| 66 | maf_a, maf_b (g/s) | A bit0 → (256B+C)/32; A bit1 → (256D+E)/32 | FAST |
| 67 | coolant_1, coolant_2 (°C) | A bit0 → B−40; A bit1 → C−40 | SLOW |
| 68 | iat_1, iat_2 (°C) | A bit0 → B−40; A bit1 → C−40 | MEDIUM |
| 6C | throttle_cmd_a (%), throttle_rel_a (%) | A bit0 → B·100/255; A bit1 → C·100/255 | FAST |
| 9F | — | raw only (format not verified) | SLOW |

- [ ] **Step 1: Write failing tests** with real values from the drive (`docs/superpowers/phase0-findings.md`, transcript replies):

```kotlin
@Test fun rpmFromRealReply() = assertEquals(listOf(801.0), PidCatalog.get(0x0C)!!.decode!!(hex("0C84")))   // 0x0C84/4
@Test fun coolantBothSensors() = assertEquals(listOf(90.0, 86.0), PidCatalog.get(0x67)!!.decode!!(hex("03827E")))
@Test fun unsupportedSensorIsNull() = assertEquals(listOf(2.03125, null), PidCatalog.get(0x66)!!.decode!!(hex("0100410000")))
@Test fun moduleVoltage() = assertEquals(listOf(14.375), PidCatalog.get(0x42)!!.decode!!(hex("3827")))
@Test fun negativeEvapPressure() = assertEquals(listOf(-1.0), PidCatalog.get(0x32)!!.decode!!(hex("FFFC")))
@Test fun o2SecondByteFFIsNull() = assertEquals(listOf(0.5, null), PidCatalog.get(0x15)!!.decode!!(hex("64FF")))
@Test fun rawOnlyPids() { assertNull(PidCatalog.get(0x41)!!.decode); assertNull(PidCatalog.get(0x9F)!!.decode) }
@Test fun unknownPidIsMediumTier() = assertEquals(Tier.MEDIUM, PidCatalog.tierOf(0xA6))
@Test fun keysUniqueAndSnakeCase() { /* all channel keys across catalog unique, match ^[a-z0-9_]+$ */ }
```

- [ ] **Step 2: Run** `./gradlew :obd-core:test --tests '*PidCatalogTest*'` — Expected: FAIL (unresolved).
- [ ] **Step 3: Implement** the table above as data.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(core): PID catalog with decoders for the Fit's 40 PIDs`.

---

### Task 2: Mode 01 splitter with learned lengths, and DTC decoding

**Files:**
- Create: `pids/Mode01Splitter.kt`, `pids/Dtc.kt`
- Test: `pids/Mode01SplitterTest.kt`, `pids/DtcTest.kt`

**Interfaces:**
- Produces:
  - `fun learnLength(singlePidPayload: ByteArray): Int?` — payload `41 PP …` → data length (`size − 2`); null if not a `41` reply.
  - `fun splitMode01(payload: ByteArray, lengths: Map<Int, Int>): Map<Int, ByteArray>?` — walks `41 PP data PP data…` using `lengths`; returns null if any PID's length is unknown or the bytes don't line up exactly (trailing bytes count as misaligned).
  - `fun decodeDtcs(payload: ByteArray): List<String>?` — payload `43|47|4A NN (2 bytes per code)…` → codes like `"P0301"`; `0000` pairs skipped; null if malformed. Letter from the top 2 bits of the first byte (P, C, B, U), then digit from the next 2 bits, then 3 hex digits.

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
@Test fun twoDtcs() = assertEquals(listOf("P0301", "U0100"), decodeDtcs(hex("430203 01C100".replace(" ", ""))))
```

- [ ] **Step 2: Run** — FAIL. **Step 3: Implement.** **Step 4: Run** — PASS.
- [ ] **Step 5: Commit** `feat(core): multi-PID splitter with learned lengths; DTC decoding`.

---

### Task 3: Tier scheduler

**Files:**
- Create: `record/TierScheduler.kt`; Test: `record/TierSchedulerTest.kt`

**Interfaces:**
- Produces: `class TierScheduler(pids: Collection<Int>, private val mediumEveryMs: Long = 1000, private val slowEveryMs: Long = 15000)` with `fun due(nowMs: Long): List<Int>` — FAST PIDs every call; MEDIUM PIDs on the first call and then whenever ≥ `mediumEveryMs` has passed since they were last returned; SLOW likewise with `slowEveryMs`. Order: FAST, then MEDIUM, then SLOW, each ascending by PID. Tiers come from `PidCatalog.tierOf`.

- [ ] **Step 1: Failing tests:** `firstCallReturnsAll`; `fastEveryCall` (calls at 0, 100, 200 → FAST PIDs every time, MEDIUM only at 0 until 1000); `slowAt15s` (SLOW at 0 and again at first call ≥ 15000); `orderIsFastMediumSlow`.
- [ ] **Step 2–4:** run FAIL → implement → run PASS.
- [ ] **Step 5: Commit** `feat(core): time-based tier scheduler`.

---

### Task 4: Records, sink and TripRecorder

**Files:**
- Create: `record/Records.kt`, `record/TripRecorder.kt`; Test: `record/TripRecorderTest.kt` (uses `FakeAdapter`)

**Interfaces:**
- Consumes: `ElmSession`, `Discovery.run`, `requestHeaderCommand`, `parseCanLines`, `reassemble`, Tasks 1–3.
- Produces (`Records.kt`):
  - `data class Sample(val tMs: Long /* epoch ms */, val source: String /* "18DAF10E", "GPS", "ADAPTER" */, val key: String, val value: Double?, val raw: String? /* hex, only when undecoded */)`
  - `data class TripEvent(val tMs: Long, val type: String, val detail: String)` — types: `connected`, `trip_start`, `trip_end`, `ecu_timeout`, `multi_pid_fallback`, `unlogged_driving`, `link_lost`, `note`.
  - `data class OncePerTripRecord(val tMs: Long, val kind: String /* "dtc_stored","dtc_pending","dtc_permanent","readiness","mode06","mode09" */, val code: String, val value: String)`
  - `interface RecordSink { fun tripStarted(tMs: Long, report: DiscoveryReport); fun samples(batch: List<Sample>); fun event(e: TripEvent); fun oncePerTrip(r: OncePerTripRecord); fun tripEnded(tMs: Long, reason: String) }`
  - `sealed interface RecorderStatus { Connecting; Waiting /* connected, engine off */; Recording(val startedMs: Long, val valuesPerSec: Double, val latest: Map<String, Double>); Ended(val reason: String) }`
- Produces (`TripRecorder.kt`): `object TripRecorder { fun run(transport: Transport, sink: RecordSink, transcript: TranscriptSink, clock: () -> Long, previousDistanceSinceClearKm: Double?): Flow<RecorderStatus> }`

Behaviour:
1. Discovery (unchanged). Then **length learning**: for each supported Mode 01 PID of each ECU, one single-PID request; record `learnLength`. PIDs whose length can't be learned are polled singly for the whole trip.
2. Wait for engine: poll `010C` every 2 s until RPM > 0 → `tripStarted`, `trip_start` event.
3. Once-per-trip reads: 0101 (decoded into `readiness` records: `mil`, `dtc_count`, plus raw), 03/07/0A via `decodeDtcs` (one record per code, or one `none` record), Mode 06 raw per MID, Mode 09 raw per PID (VIN decoded).
4. Missed driving: when `distance_since_clear` is first read, if `previousDistanceSinceClearKm != null` and the new value exceeds it by ≥ 1 km → `unlogged_driving` event with the difference in km.
5. Polling: each round `TierScheduler.due(now)`; group by ECU; chunk ≤ 6 when `multiPidSupported` and every PID in the chunk has a learned length; decode via `splitMode01` + catalog; undecodable or misaligned → one `Sample` per PID (or per reply) with `raw`. Multi-PID failure fallback from Phase 0 kept (event `multi_pid_fallback`). `ATRV` every 15 s as source `ADAPTER`, key `adapter_voltage`.
6. Samples go to `sink.samples` in batches at least every 500 ms.
7. Trip end per Global Constraints; reasons `engine_off`, `no_response`, `link_lost`, `stopped` (cancellation). On end: attempt `03` once more (tolerate failure), `tripEnded`, then return to step 2 (next trip in the same connection) unless the link is gone.
8. The transcript keeps everything from Phase 0 only for discovery and length learning; polling traffic is not transcribed (sizes: 16 MB per 36 min otherwise).

- [ ] **Step 1: Failing tests** (virtual time, `FakeAdapter` with 29-bit replies as in Phase 0 tests):
  - `learnsLengthsThenPollsMulti` — single-PID replies set lengths; later requests are multi-PID chunks of ≤ 6.
  - `samplesDecodedWithSourceHeader` — an RPM sample with `source == "18DAF10E"`, `key == "rpm"`, value from the scripted reply.
  - `waitsForEngineBeforeTripStart` — `010C` returns RPM 0 for 10 s, then 800 → `tripStarted` called once, after 10 s.
  - `shortStallDoesNotEndTrip` — RPM 0 for 20 s mid-trip, then back → no `tripEnded` in between.
  - `engineOffEndsTripAfter30s` — RPM 0 from t → `tripEnded(reason = "engine_off")` at ≥ t+30 s.
  - `unloggedDrivingEvent` — previous 100.0 km, first read 112 km → event detail contains `12`.
  - `dtcRecords` — `03` → `43020301C100` gives records `P0301` and `U0100` and `07` → `4700` gives one `none` record.
  - `misalignedReplyStoredRaw` — a multi reply that doesn't split → samples with non-null `raw`, null `value`.
- [ ] **Step 2–4:** FAIL → implement → PASS (`./gradlew :obd-core:test`).
- [ ] **Step 5: Commit** `feat(core): trip recorder with tiers, length learning and trip lifecycle`.

---

### Task 5: Trip summarizer

**Files:**
- Create: `record/TripSummarizer.kt`; Test: `record/TripSummarizerTest.kt`

**Interfaces:**
- Produces: `data class TripSummary(val columns: LinkedHashMap<String, Double?>)` and `object TripSummarizer { fun summarize(startMs: Long, endMs: Long, samples: Sequence<Sample>, dtcCount: Int): TripSummary }`. Column keys (SI units, absent → null; never 0 as a stand-in):
  `duration_s, distance_km (∫speed dt, gaps > 5 s not integrated), gps_distance_km, moving_s (speed > 3 km/h), idle_s (rpm > 0 and speed ≤ 3), speed_avg_kmh (moving only), speed_max_kmh, rpm_avg, rpm_max, coolant_start_c, coolant_max_c, warmup_s (time until coolant_1 ≥ 80 °C; null if never), stft_avg, ltft_avg, ltft_idle_avg, ltft_cruise_avg (speed ≥ 60 km/h), load_avg, load_max, iat_avg, iat_max, baro_avg_kpa, module_voltage_min, module_voltage_max, adapter_voltage_first, fuel_level_start, fuel_level_end, fuel_used_l (Σ maf_a·dt / 14.7 / 745 g/L), economy_l_per_100km, catalyst_temp_max_c, dtc_count, values_per_s, longest_gap_s (largest gap between rpm samples)`.

- [ ] **Step 1: Failing tests** with a synthetic sample sequence (built in the test, not shipped): `distanceIntegratesSpeed` (36 km/h for 100 s at 0.5 s steps → 1.0 km ± 0.01), `gapNotIntegrated`, `warmupNullWhenNeverWarm`, `idleVsMoving`, `fuelFromMaf` (constant 10 g/s for 147 s → 0.1342 L ± 0.001), `absentChannelIsNull`.
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(core): trip summary computation`.

---

### Task 6: Room database and batching sink

**Files:**
- Modify: `gradle/libs.versions.toml`, root and `app/build.gradle.kts` (KSP + Room)
- Create: `app/.../data/Entities.kt`, `Daos.kt`, `FitDatabase.kt`, `RoomRecordSink.kt`
- Test: `app/src/test/.../data/RoomRecordSinkTest.kt` (JVM test with an in-memory fake `TripStore` interface — see below; no Robolectric)

**Interfaces:**
- Produces:
  - Entities: `TripEntity(id: Long autogen, startMs, endMs?, closeReason?, vin?, protocol?, discoveryJson, appVersion)`, `SampleEntity(tripId, tMs, source, key, value: Double?, raw: String?)` (index on `tripId, tMs`), `EventEntity(tripId, tMs, type, detail)`, `OncePerTripEntity(tripId, tMs, kind, code, value)`, `SummaryEntity(tripId PK, json)` (columns map as JSON so new columns need no migration).
  - `interface TripStore { fun openTrip(...): Long; fun insertSamples(tripId, List<Sample>); fun insertEvent(...); fun insertOnce(...); fun closeTrip(tripId, endMs, reason, summary: TripSummary); fun closeInterrupted(nowMs: Long): Int; fun lastDistanceSinceClearKm(): Double? }` with `RoomTripStore(db)` implementing it.
  - `class RoomRecordSink(store: TripStore, clock: () -> Long, flushEveryMs: Long = 2000) : RecordSink` — buffers samples, flushes on interval, on `tripEnded`, and `close()`; computes the summary on `tripEnded` by streaming the trip's samples from the store.
  - Database version 1, `exportSchema = true` with schema JSON committed under `app/schemas/`. No destructive migrations (spec).
- [ ] **Step 1: Failing tests** against an in-memory `FakeTripStore`: `flushesWithin2s`, `flushesOnTripEnd`, `summaryWrittenOnTripEnd`, `openTripClosedAsInterrupted` (an open trip from a previous run → `closeInterrupted` sets reason `interrupted`, keeps samples).
- [ ] **Step 2–4:** FAIL → implement → PASS (`./gradlew :app:testDebugUnitTest :app:assembleDebug`).
- [ ] **Step 5: Commit** `feat(app): Room storage with batching record sink`.

---

### Task 7: GPS sampler

**Files:**
- Create: `app/.../gps/GpsSampler.kt`; Test: `app/src/test/.../gps/GpsSamplerTest.kt`
- Modify: manifest (`ACCESS_FINE_LOCATION`, service type `location` added to the trip service)

**Interfaces:**
- Produces: `fun locationToSamples(tMs: Long, lat: Double, lon: Double, altM: Double?, speedMps: Float?, bearingDeg: Float?, accuracyM: Float?): List<Sample>` (pure, tested; keys `gps_lat, gps_lon, gps_alt_m, gps_speed_kmh, gps_bearing_deg, gps_accuracy_m`, source `GPS`; absent fields omitted) and `class GpsSampler(context, onSamples: (List<Sample>) -> Unit)` with `start()` / `stop()` using `LocationManager.GPS_PROVIDER` at 1000 ms.
- [ ] **Step 1: Failing tests:** `convertsSpeedToKmh` (10 m/s → 36.0), `omitsMissingFields`, `noFixNoSamples` (sampler started, no location callback → `onSamples` never called; test the pure function boundary plus a fake callback source).
- [ ] **Step 2–4:** FAIL → implement → PASS.
- [ ] **Step 5: Commit** `feat(app): GPS samples`.

---

### Task 8: Trip service

**Files:**
- Create: `app/.../TripService.kt`; Modify: manifest, `CaptureService.kt` (becomes diagnostic-only, unchanged behaviour)

**Interfaces:**
- Consumes: `BluetoothSppTransport`, `TripRecorder.run`, `RoomRecordSink`, `GpsSampler`, `RoomTripStore`.
- Produces: `TripService` — foreground service (types `connectedDevice|location`), actions `com.fitlogger.app.action.START_TRIPS` / `STOP_TRIPS`, `companion object { val status: StateFlow<RecorderStatus?> }`. On start: `closeInterrupted`, connect, run the recorder with `previousDistanceSinceClearKm = store.lastDistanceSinceClearKm()`, GPS on only while a trip is recording (GPS samples go to the same sink with the current trip). Notification: "Waiting for engine" / "Recording — 14 min, 112 values/s" / end reason. Same run-id, wake-lock and permission handling as Phase 0's service (copy the patterns, don't share mutable state with `CaptureService`).
- [ ] **Step 1:** Implement; **Step 2:** `./gradlew :app:assembleDebug` passes; **Step 3:** Commit `feat(app): trip service`.

---

### Task 9: Screens

**Files:**
- Create: `ui/LiveScreen.kt`, `ui/TripsScreen.kt`, `ui/SettingsScreen.kt`, `ui/Units.kt`; Modify: `MainActivity.kt` (bottom navigation with Live / Trips / Settings)
- Test: `app/src/test/.../ui/UnitsTest.kt`

**Interfaces:**
- Produces: `object Units { fun display(key: String, siValue: Double, imperial: Boolean): String }` — km/h→mph, °C→°F, km→mi, kPa→psi, L→gal, L/100km→mpg, others unchanged; 1 decimal, except rpm and percentages with 0.
- Live: status line (Connecting / Waiting for engine / Recording + duration + values/s / Ended: reason), key readings (speed, rpm, coolant_1, stft_b1, ltft_b1, module_voltage), active DTC list, then every latest value with its age in seconds. Start/Stop button (manual in this phase).
- Trips: newest first — date, duration, distance, economy, DTC flag; tap → summary table (all summary columns, display units).
- Settings: adapter picker (moved from Phase 0 screen), imperial/metric toggle (default imperial), "Diagnostic capture" (opens the Phase 0 screen), "Delete all data" with confirmation.
- [ ] **Step 1:** Failing `UnitsTest`: `mph` (100 km/h → "62.1 mph"), `fahrenheit` (90 °C → "194.0 °F"), `mpg` (5.0 L/100 km → "47.0 mpg"), `rpmNoDecimals`.
- [ ] **Step 2–4:** FAIL → implement → PASS; `./gradlew :app:assembleDebug`.
- [ ] **Step 5: Commit** `feat(app): live, trips and settings screens`.

---

### Task 10: Release 0.2.0 and owner test

- [ ] Build signed `0.2.0` (versionCode 200) as in Phase 0 fixes; owner publishes release `v0.2.0` from the GitHub UI (tag pushes are blocked from the session).
- [ ] Owner checklist: install over 0.1.4; Settings → pick adapter; allow location ("While using the app"); start the engine; Live → **Start**; check Waiting → Recording; drive 20+ min including a stop of under 30 s with the engine off (should stay one trip); park and switch off, wait 40 s → trip ends on its own as `engine_off`; Trips shows the trip with sensible distance, speed and economy; upload a photo of the summary.
