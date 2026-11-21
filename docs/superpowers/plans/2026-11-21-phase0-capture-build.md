# Phase 0 Capture Build Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A signed Android app the owner installs from a GitHub Release, which connects to the OBDLink MX+, discovers everything the 2019 Fit will report, polls every supported standard reading, and saves a complete timed transcript the owner can share back.

**Architecture:** Two Gradle modules. `obd-core` is pure Kotlin/JVM (no Android SDK) holding the adapter protocol, frame parsing, discovery and the capture loop behind a `Transport` interface, so it is unit-tested in this cloud session with a scripted fake adapter. `app` is the Android shell: Bluetooth Classic SPP transport, a foreground service that runs the capture, and one Compose screen. The Android module is built only on GitHub Actions (the SDK host is blocked here).

**Tech Stack:** Kotlin 2.1.21, Gradle 8.14.3 (wrapper), Android Gradle Plugin 8.10.1, JDK 17 toolchain, kotlinx-coroutines 1.10.2, kotlinx-serialization-json 1.8.1, JUnit 5, Jetpack Compose (Compose BOM 2025.05.01, Material 3), GitHub Actions. compileSdk/targetSdk 36, minSdk 31. If a pinned version fails to resolve, use the nearest older stable release and note it in the commit message.

**Spec:** `docs/superpowers/specs/2026-11-21-fit-obd-logger-design.md` (see "Phased delivery → Phase 0", "Anti-goals", "Delivery and updates").

## Global Constraints

- Read-only toward the car: the only Mode commands ever sent are `01`, `03`, `06`, `07`, `09`, `0A` plus `AT`/`ST` adapter commands. Never send Mode `04` (clear codes), `08`, `2F`, `31`, `3B`, or any write. Enforced in code (Task 2).
- No fake, demo, or simulated data anywhere in the app module. Test fakes live only under `obd-core/src/test`.
- Package name / applicationId: `com.fitlogger.app`. App label: `Fit Logger`.
- Phase 0 is started and stopped manually. No auto-start.
- Bluetooth SPP UUID: `00001101-0000-1000-8000-00805F9B34FB`.
- Adapter init sequence (exact order): `ATZ`, `ATE0`, `ATL0`, `ATS0`, `ATH1`, `ATSP6`, then informational `ATI`, `STDI`, `ATDPN`, `ATRV`.
- Every byte sent and received is written to the transcript, with timing, before it is parsed.
- Transcript is flushed to disk at least every 2 seconds and on stop.
- Releases are signed with one keystore for the life of the app (Task 8). Never regenerate it.

## Review Focus

1. Adapter output arriving in fragments across several socket reads, with `\r`, stray `\u0000` bytes, and the `>` prompt only in the last chunk → session must reassemble and return one response (Task 2 test `fragmentedResponse`).
2. Adapter text that isn't data: `SEARCHING...` before data, `NO DATA`, `UNABLE TO CONNECT`, `CAN ERROR`, `BUS INIT: ...ERROR`, `STOPPED`, `?`, and the `ATZ` banner with echo still on → classified, recorded, never a crash (Task 2 test `classifiesNonDataReplies`).
3. Two ECUs answering one functional request, with their multi-frame replies interleaved (`7E8` and `7E9` frames mixed) → reassembled per header (Task 3 test `interleavedMultiFrameFromTwoEcus`).
4. Ignition on but engine off, or car fully off → discovery finishes with empty/partial results and the capture keeps the transcript; nothing loops forever (Task 4 test `discoveryWithNoEcus`, Task 5 test `pollerWithNoSupportedPids`).
5. Bluetooth link dropping mid-capture (read returns -1 / throws) → capture stops cleanly, transcript flushed, status says why (Task 5 test `transportFailureEndsCapture`).

---

## File Structure

```
settings.gradle.kts                  modules: :obd-core, :app
build.gradle.kts                     plugin versions (apply false)
gradle/libs.versions.toml            all versions above
gradlew, gradle/wrapper/*            wrapper for Gradle 8.14.3
.github/workflows/ci.yml             test core + assembleDebug on push/PR
.github/workflows/release.yml        signed release APK on tag v*
obd-core/build.gradle.kts            kotlin("jvm"), serialization, junit5
obd-core/src/main/kotlin/com/fitlogger/obd/
  Transport.kt                       Transport interface
  Transcript.kt                      TranscriptEntry, TranscriptSink, JsonlTranscriptSink
  ElmSession.kt                      command/response over Transport, safety guard
  ElmResponse.kt                     sealed response type + classifier
  CanFrames.kt                       CanFrame parsing + ISO-TP reassembly
  SupportedPids.kt                   bitmap decoding
  Discovery.kt                       DiscoveryReport + Discovery.run
  Capture.kt                         CaptureConfig, CaptureStatus, Capture.run
obd-core/src/test/kotlin/com/fitlogger/obd/
  FakeAdapter.kt                     scripted Transport for tests
  *Test.kt                           one per main file
app/build.gradle.kts
app/src/main/AndroidManifest.xml
app/src/main/kotlin/com/fitlogger/app/
  BluetoothSppTransport.kt
  CaptureService.kt
  MainActivity.kt
  LogExporter.kt
app/src/main/res/xml/file_paths.xml
release/fitlogger-release.jks        committed (Task 8); password is a GitHub secret
```

---

### Task 1: Project skeleton, GitHub repo, CI

**Files:**
- Create: everything under "File Structure" except Kotlin sources beyond a placeholder, `release.yml` and `release/`.
- Create: `obd-core/src/test/kotlin/com/fitlogger/obd/SmokeTest.kt`
- Create: `.gitignore` (standard Android: `build/`, `.gradle/`, `local.properties`, `*.iml`, `.idea/`)

**Interfaces:**
- Produces: buildable `:obd-core` (JVM tests runnable here) and `:app` (empty `MainActivity` showing "Fit Logger").

- [ ] **Step 1: Owner creates an empty private GitHub repo** named `fit-logger` (no README). Ask the owner for their GitHub username, then call `add_repo` with `access: "push"` and set it as `origin`.
- [ ] **Step 2: Generate the wrapper** with `/opt/gradle/bin/gradle wrapper --gradle-version 8.14.3`.
- [ ] **Step 3: Write `SmokeTest`** asserting `1 + 1 == 2` under JUnit 5.
- [ ] **Step 4: Run** `./gradlew :obd-core:test` — Expected: BUILD SUCCESSFUL, 1 test passed. (Do not build `:app` here; the Android SDK is unavailable. If `settings.gradle.kts` fails to configure without the SDK, gate the `:app` include on `System.getenv("CI") != null || file("local.properties").exists()`.)
- [ ] **Step 5: Write `ci.yml`**: on push and pull_request; `ubuntu-latest`; `actions/checkout@v4`, `actions/setup-java@v4` (temurin 17), `gradle/actions/setup-gradle@v4`; run `./gradlew :obd-core:test :app:assembleDebug`; upload the debug APK as an artifact.
- [ ] **Step 6: Commit and push** to `main`; confirm the workflow passes (owner can check the Actions tab, or ask them).

```bash
git add -A && git commit -m "chore: project skeleton with core module and CI"
git push -u origin main
```

---

### Task 2: Transcript and ElmSession

**Files:**
- Create: `Transport.kt`, `Transcript.kt`, `ElmResponse.kt`, `ElmSession.kt`, test `FakeAdapter.kt`, `ElmSessionTest.kt`, `TranscriptTest.kt`

**Interfaces:**
- Produces:
  - `interface Transport { suspend fun write(bytes: ByteArray); suspend fun read(buf: ByteArray): Int /* -1 = closed */; fun close() }`
  - `data class TranscriptEntry(val tMs: Long, val wallIso: String, val dir: Dir, val text: String)`; `enum class Dir { TX, RX, NOTE }`
  - `interface TranscriptSink { fun record(e: TranscriptEntry); fun flush(); fun close() }`
  - `class JsonlTranscriptSink(file: java.io.File, flushEveryMs: Long = 2000, clock: () -> Long)` — one JSON object per line: `{"t":..,"wall":"..","dir":"TX","text":".."}`
  - `sealed interface ElmResponse { val raw: String }` with `Lines(raw, lines: List<String>)`, `NoData(raw)`, `AdapterError(raw, kind: ErrorKind)`, `Timeout(raw)`; `enum class ErrorKind { UNABLE_TO_CONNECT, CAN_ERROR, BUS_INIT, BUS_ERROR, STOPPED, UNKNOWN_COMMAND, BUFFER_FULL, OTHER }`
  - `class ElmSession(transport: Transport, sink: TranscriptSink, clock: () -> Long)` with `suspend fun command(cmd: String, timeoutMs: Long = 2000): ElmResponse` and `class ForbiddenCommandException(cmd: String): Exception`
- `FakeAdapter(script: Map<String, List<String>>)`: on write of `CMD\r`, queues the reply chunks for that normalized command (spaces removed, uppercase), each chunk returned by a separate `read`; unknown commands reply `?\r\r>`; `failAfterReads: Int?` makes `read` return -1.

- [ ] **Step 1: Write failing tests** in `ElmSessionTest`:

```kotlin
@Test fun fragmentedResponse() = runTest {
  val fake = FakeAdapter(mapOf("010C" to listOf("7E8044", "10C1AF8\r", "\u0000\r>")))
  val r = ElmSession(fake, NullSink, { 0L }).command("010C")
  assertEquals(listOf("7E804410C1AF8"), (r as ElmResponse.Lines).lines)
}
@Test fun classifiesNonDataReplies() = runTest {
  // each reply ends with "\r\r>"
  // "SEARCHING...\r7E803410D00" -> Lines(["7E803410D00"])   (SEARCHING... line dropped)
  // "NO DATA"            -> NoData
  // "UNABLE TO CONNECT"  -> AdapterError(UNABLE_TO_CONNECT)
  // "CAN ERROR"          -> AdapterError(CAN_ERROR)
  // "BUS INIT: ...ERROR" -> AdapterError(BUS_INIT)
  // "STOPPED"            -> AdapterError(STOPPED)
  // "?"                  -> AdapterError(UNKNOWN_COMMAND)
  // "ATZ\r\rELM327 v1.4b" (echo on) -> Lines(["ELM327 v1.4b"]) (echoed command line dropped)
}
@Test fun timeoutReturnsPartial() = runTest { /* reply never contains '>' -> Timeout(raw = what arrived) after timeoutMs (use virtual time) */ }
@Test fun forbiddenModesRejected() = runTest {
  listOf("04", "08 01", "2F0101", "3101", "3B01").forEach {
    assertThrows<ForbiddenCommandException> { runBlocking { session.command(it) } }
  }
  // and nothing was written to the transport
}
@Test fun everyByteTranscribedBeforeParse() = runTest { /* sink receives TX "010C" then RX with the exact raw text incl. \r and > (escaped), in order */ }
```

And `TranscriptTest.flushesOnIntervalAndClose`: entries appear in the file after the clock advances 2000 ms, and all entries are present after `close()`.

- [ ] **Step 2: Run** `./gradlew :obd-core:test` — Expected: FAIL (unresolved references).
- [ ] **Step 3: Implement.** `command` appends `\r`, writes, then reads into a buffer until `>` is seen or `timeoutMs` elapses (`withTimeoutOrNull`). Strip `\u0000`, split on `\r`/`\n`, drop blank lines, the echoed command line, and `SEARCHING...`. Safety guard: a command not starting with `AT`/`ST` (case-insensitive, spaces ignored) must have a first byte in `{01,03,06,07,09,0A}`, else throw before writing.
- [ ] **Step 4: Run** `./gradlew :obd-core:test` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(core): ELM session with transcript and read-only guard`.

---

### Task 3: CAN frame parsing and ISO-TP reassembly

**Files:**
- Create: `CanFrames.kt`, test `CanFramesTest.kt`

**Interfaces:**
- Consumes: `ElmResponse.Lines.lines` (headers on, spaces off, so each line is `HHH` + hex bytes, e.g. `7E804410C1AF8`).
- Produces:
  - `data class CanFrame(val header: Int, val data: ByteArray)` (data includes the PCI byte)
  - `fun parseCanLines(lines: List<String>): List<CanFrame>` — ignores lines that aren't 3-hex-digit header + even-length hex
  - `fun reassemble(frames: List<CanFrame>): Map<Int, ByteArray>` — per header, the ISO-TP payload with PCI bytes removed (single frame `0L`, first frame `1L LL`, consecutive `2N`)

- [ ] **Step 1: Write failing tests:**

```kotlin
@Test fun singleFrame() {
  val m = reassemble(parseCanLines(listOf("7E804410C1AF8")))
  assertArrayEquals(hex("410C1AF8"), m[0x7E8])
}
@Test fun multiFrameVin() {
  val lines = listOf("7E8101449020131484D", "7E82147424531363132", "7E82235313233343536")
  // payload: 49 02 01 + 17 VIN bytes = 20 bytes (0x014)
  assertEquals(0x14, reassemble(parseCanLines(lines))[0x7E8]!!.size)
}
@Test fun interleavedMultiFrameFromTwoEcus() { /* 7E8 FF, 7E9 SF, 7E8 CF, 7E8 CF -> both headers correct */ }
@Test fun ignoresGarbageLines() { /* "SEARCHING...", "7E8", "XYZ123", odd-length hex -> skipped, no throw */ }
@Test fun truncatedMultiFrameIsDropped() { /* FF claims 20 bytes, only 1 CF arrives -> header absent from map */ }
```

- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement** as specified.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(core): CAN frame parsing and ISO-TP reassembly`.

---

### Task 4: Supported-PID bitmaps and discovery

**Files:**
- Create: `SupportedPids.kt`, `Discovery.kt`, tests `SupportedPidsTest.kt`, `DiscoveryTest.kt`

**Interfaces:**
- Consumes: `ElmSession.command`, `parseCanLines`, `reassemble`.
- Produces:
  - `fun decodeSupportedBitmap(base: Int, bytes: ByteArray /* 4 bytes A..D */): Set<Int>` — bit 7 of A = PID `base+1`, …, bit 0 of D = `base+32`
  - `@Serializable data class EcuInfo(val responseHeader: Int, val mode01Pids: Set<Int>, val mode06Mids: Set<Int>, val mode09Pids: Set<Int>)`
  - `@Serializable data class DiscoveryReport(val adapterInfo: Map<String, String> /* ATI, STDI, ATDPN, ATRV -> raw */, val ecus: List<EcuInfo>, val vin: String?, val multiPidSupported: Boolean, val meanResponseMs: Double?)`
  - `object Discovery { suspend fun run(session: ElmSession, clock: () -> Long): DiscoveryReport }`
- Request header for an ECU whose response header is `R` is `R - 8` (e.g. `7E8` → `ATSH7E0`).

- [ ] **Step 1: Write failing tests:**

```kotlin
@Test fun bitmap() {
  // 0100 -> 41 00 BE 3F A8 13 : PIDs 01,03,04,05,06,07,0B,0C,0D,0E,0F,10,11,13,15,1C,1F,20
  assertEquals(setOf(0x01,0x03,0x04,0x05,0x06,0x07,0x0B,0x0C,0x0D,0x0E,0x0F,0x10,0x11,0x13,0x15,0x1C,0x1F,0x20),
    decodeSupportedBitmap(0x00, hex("BE3FA813")))
}
@Test fun discoveryWalksBitmapsPerEcu() = runTest {
  // script: init commands OK; ATSH7DF; 0100 answered by 7E8 and 7E9; for 7E0: 0100 (bit for 0x20 set),
  // 0120 (bit for 0x40 clear) -> stops at 0120; for 7E1: 0100 only.
  // Expect: ecus has headers 7E8 and 7E9; 7E8.mode01Pids = PIDs from both bitmaps without 0x20/0x40 markers;
  // 7E9.mode01Pids = PIDs from its 0100 only; no 0140 request was sent to 7E0.
}
@Test fun readsVinFromMode09() = runTest { /* multi-frame 0902 -> vin = 17 ASCII chars */ }
@Test fun detectsMultiPid() = runTest { /* "010C0D" reply contains both 0C and 0D -> multiPidSupported = true; reply with only one -> false */ }
@Test fun discoveryWithNoEcus() = runTest { /* every OBD command -> NO DATA / UNABLE TO CONNECT: report has ecus = [], vin = null, completes */ }
```

- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement `Discovery.run`:** send init sequence (Global Constraints) with `ATZ` timeout 3000 ms; record informational replies in `adapterInfo`; `ATSH7DF` + `0100` to find responding headers; for each header, `ATSH<req>` and walk `0100, 0120, …` while the previous bitmap's last bit is set; same walk for `0600…` (MIDs) and `0900…`; `0902` for VIN from the first ECU that answers; multi-PID probe `010C0D` on the first ECU if it supports both. `meanResponseMs` = mean wall time of all OBD (non-AT) commands that returned `Lines`. Supported-marker PIDs (`0x20, 0x40, …`) are excluded from `mode01Pids`.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** `feat(core): supported-PID discovery across ECUs`.

---

### Task 5: Capture loop

**Files:**
- Create: `Capture.kt`, test `CaptureTest.kt`

**Interfaces:**
- Consumes: `ElmSession`, `Discovery`, `DiscoveryReport`.
- Produces:
  - `data class CaptureConfig(val batteryEveryMs: Long = 30_000, val maxPidsPerRequest: Int = 6)`
  - `sealed interface CaptureStatus` — `Initializing`, `Discovered(report: DiscoveryReport)`, `Polling(requests: Long, requestsPerSec: Double, lastError: String?)`, `Ended(reason: String)`
  - `object Capture { fun run(transport: Transport, sink: TranscriptSink, clock: () -> Long, config: CaptureConfig = CaptureConfig()): Flow<CaptureStatus> }` — runs until the collector cancels or the transport fails; writes `discovery` as a `NOTE` entry (JSON) to the transcript.

- [ ] **Step 1: Write failing tests:**

```kotlin
@Test fun onceReadsThenRoundRobin() = runTest {
  // after discovery: sends 0101, 0141 (if supported), 03, 07, 0A, each supported Mode 06 MID ("06" + MID), Mode 09 PIDs
  // then polls every supported Mode 01 PID, grouped up to 6 per request when multiPidSupported, singly otherwise;
  // every PID appears in each round; ATRV at most once per batteryEveryMs.
}
@Test fun pollerWithNoSupportedPids() = runTest { /* report with no ecus -> emits Ended("no ECUs responded") and stops; no busy loop */ }
@Test fun transportFailureEndsCapture() = runTest { /* FakeAdapter(failAfterReads = n) -> Ended(reason contains "connection lost"); sink flushed and closed */ }
@Test fun neverSendsForbiddenModes() = runTest { /* collect all TX entries in a recording sink: none start with 04/08/2F/31/3B */ }
```

- [ ] **Step 2: Run** — Expected: FAIL.
- [ ] **Step 3: Implement.** `Polling` is emitted at most once a second. Consecutive errors are counted and noted; after 30 s of only `NoData`/`AdapterError`/`Timeout` replies, emit `Ended("car stopped responding")`.
- [ ] **Step 4: Run** `./gradlew :obd-core:test` — Expected: PASS (all core tests).
- [ ] **Step 5: Commit** `feat(core): capture loop with once-per-trip reads and round-robin polling`.

---

### Task 6: Android Bluetooth transport and foreground service

**Files:**
- Create: `BluetoothSppTransport.kt`, `CaptureService.kt`
- Modify: `app/src/main/AndroidManifest.xml`

**Interfaces:**
- Consumes: `Transport`, `JsonlTranscriptSink`, `Capture.run`, `CaptureStatus`.
- Produces:
  - `class BluetoothSppTransport(device: BluetoothDevice) : Transport` with `suspend fun connect()` (secure-then-insecure RFCOMM fallback: try `createRfcommSocketToServiceRecord(SPP_UUID)`, on failure `createInsecureRfcommSocketToServiceRecord`); I/O on `Dispatchers.IO`.
  - `CaptureService` — foreground service, `foregroundServiceType="connectedDevice"`. Intents `ACTION_START` (extra `device_address`) and `ACTION_STOP`. Exposes `companion object { val status: StateFlow<CaptureStatus?>; val currentLogDir: StateFlow<File?> }`. Each capture writes to `filesDir/captures/<yyyyMMdd-HHmmss>/transcript.jsonl` and `discovery.json`.
- Manifest permissions: `BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`, `WAKE_LOCK`.

- [ ] **Step 1: Implement transport and service.** Notification text: `Capturing — <requests> requests, <rate>/s` or the `Ended` reason. Hold a partial wake lock while capturing; release on end. Stop the service when the flow ends.
- [ ] **Step 2: Push and verify CI** builds `:app:assembleDebug` — Expected: green workflow. (No device tests; real behaviour is checked in Task 9.)
- [ ] **Step 3: Commit** `feat(app): Bluetooth SPP transport and capture service`.

---

### Task 7: Screen and log sharing

**Files:**
- Create: `MainActivity.kt` (replace placeholder), `LogExporter.kt`, `res/xml/file_paths.xml`
- Modify: `AndroidManifest.xml` (FileProvider `com.fitlogger.app.files`)

**Interfaces:**
- Consumes: `CaptureService.status`, `CaptureService.currentLogDir`.
- Produces: `object LogExporter { fun zipCaptures(context: Context): File }` — zips every folder in `filesDir/captures/` into `cacheDir/fit-logger-captures-<date>.zip`.

- [ ] **Step 1: Implement one Compose screen:** request `BLUETOOTH_CONNECT` and `POST_NOTIFICATIONS`; dropdown of bonded devices (default-select a name containing `OBDLink`); **Start capture** / **Stop capture** button; status card (state, requests, rate, VIN and ECU count once discovered, last error); list of past captures with size; **Share logs** button that zips and opens the share sheet. Dark theme, large text.
- [ ] **Step 2: Push and verify CI** — Expected: green.
- [ ] **Step 3: Commit** `feat(app): capture screen and log sharing`.

---

### Task 8: Signed release pipeline

**Files:**
- Create: `release/fitlogger-release.jks`, `.github/workflows/release.yml`
- Modify: `app/build.gradle.kts` (release `signingConfig` reading env vars)

**Interfaces:**
- Produces: tagging `v0.1.0` produces a GitHub Release with `fit-logger-v0.1.0.apk`.

- [ ] **Step 1: Generate the keystore once:** `keytool -genkeypair -keystore release/fitlogger-release.jks -alias fitlogger -keyalg RSA -keysize 4096 -validity 36500 -dname "CN=Fit Logger"` with a random 32-character password (same for store and key). Write the password to `/home/user/fit-logger-SIGNING-PASSWORD.txt` (outside the repo) and tell the owner to (a) save it in a password manager and (b) add it as repository secret `RELEASE_KEYSTORE_PASSWORD` in GitHub → Settings → Secrets and variables → Actions. Do not print it in chat. Delete the file after the owner confirms.
- [ ] **Step 2: Signing config:** release build uses `release/fitlogger-release.jks`, alias `fitlogger`, passwords from env `RELEASE_KEYSTORE_PASSWORD`; if the env var is missing, the release build fails (never falls back to debug signing).
- [ ] **Step 3: `release.yml`:** on push of tags `v*`; same setup as CI; `./gradlew :obd-core:test :app:assembleRelease`; rename APK to `fit-logger-${tag}.apk`; create a release with `softprops/action-gh-release@v2` (permissions `contents: write`). `versionName` from the tag, `versionCode` from `github.run_number`.
- [ ] **Step 4: Commit, push, tag `v0.1.0`** and confirm the release has the APK.

```bash
git add release/ .github/workflows/release.yml app/build.gradle.kts
git commit -m "build: signed release pipeline"
git push && git tag v0.1.0 && git push origin v0.1.0
```

---

### Task 9: In-car test with the owner

Not code. Hand the owner this checklist:

- [ ] Download `fit-logger-v0.1.0.apk` from the GitHub Release on the phone; allow "install unknown apps" for the browser; install.
- [ ] Pair the MX+ in Android Bluetooth settings (press its button first) if not already paired.
- [ ] Open Fit Logger, grant permissions, select the MX+.
- [ ] In the car: start the engine, tap **Start capture**. Watch for VIN and ECU count to appear.
- [ ] Drive 15–30 minutes normally, including some idle, city and highway. Screen can be off.
- [ ] Park, tap **Stop capture** before or right after turning the engine off.
- [ ] Bonus: a second capture starting from a cold engine (car sat for several hours).
- [ ] Tap **Share logs**, save the zip, and send it back (e.g. upload into this conversation when on Wi-Fi).

Success: `discovery.json` lists the engine ECU with its supported PIDs and a VIN, and `transcript.jsonl` shows continuous polling for the whole drive. Those files become the test fixtures and tuning data for the Phase 1 plan.
