# Phase 0 follow-ups

Known small issues and decisions from the Phase 0 build reviews, to triage when planning Phase 1. None was judged to block the Phase 0 test drive.

Items marked **fixed in v0.2.0 (Phase 1)** were addressed by the v1 build (branch `claude/bold-ritchie-hmphej`); items marked **partly fixed** say which part is still open. Everything else is unchanged. Known issues of the v1 build itself are in `docs/superpowers/v1-known-issues.md`.

## Deferred minors and parked items
- Task 2: minor (deferred): late reply after Timeout desyncs next command; command() not serialized — Ruling: carry into Task 5 dispatch (drain stale input before each command + Mutex), since the poller relies on it. — **fixed in v0.2.0 (Phase 1)**
- Task 2: minor (deferred): JsonlTranscriptSink.close() leaks stream if flush throws (use try/finally). — **fixed in v0.2.0 (Phase 1)**
- Task 2: minor (deferred): sink IOException propagates via ElmSession.note() — behavior unstated.
- Task 2: minor (deferred): missing tests: transport-closed path, timeout NOTE, tMs/wall values, \u0000 escaping.
- Task 2: minor (deferred): FakeAdapter double uppercase(); classify AdapterError-with-data comment.
- Task 2: minor (deferred): out-of-scope note: any AT/ST command passes the guard (by design).
- Task 3: minor (deferred): CanFrame is plain class w/ content equals (no copy/destructuring).
- Task 3: minor (deferred): FF length <8 / 0 / 32-bit escape accepted; invalid SF leaves prior done message.
- Task 3: parked — plan-mandated: reassemble keeps only last message per header — Ruling: fine for Phase 0 (raw transcript keeps everything; Mode 06/03 multi-message handled in Phase 1 by parsing transcript) — cost: Phase 1 may need a List-returning variant. — **fixed in v0.2.0 (Phase 1)**
- Task 3: minor (deferred): untested seq wrap, repeated FF, second message overwrite; header >0x7FF not range-checked.
- Task 4: minor (deferred): meanResponseMs non-null path, ATZ/probe timeouts, NoData/Timeout no-ECU variants untested; 0x40+ marker only unit-tested; obscure fixtures; no RED run (TDD slip).
- Task 5: minor (deferred): sink IOException reported as "connection lost".
- Task 5: minor (deferred): selectsHeaderOnlyWhenEcuChanges under-asserts; transportFailure test doesn't assert single Ended; 30s path untested with Timeout replies; assertNull wrapper / index readability; no RED for ElmSession change.
- Task 5: minor (deferred): multiPidSupported probed on first ECU but applied to all (controller decision).
- Task 6: minor (deferred): remote disconnect not detected by available()/isConnected → falls back to write IOException / 30s silence (each discovery cmd costs 2s timeout) — consider ACL_DISCONNECTED. — **fixed in v0.2.0 (Phase 1)**
- Task 6: minor (deferred): STOP/START races (unconditional stopSelf in finally loses a START; old capture overwrites new status; same-second dirs merge). — **fixed in v0.2.0 (Phase 1)**
- Task 6: minor (deferred): wake lock release race main vs Default thread → possible "under-locked" crash; use setReferenceCounted(false)+@Volatile. — **fixed in v0.2.0 (Phase 1)**
- Task 6: minor (deferred): notification channel/PendingIntent rebuilt every update; slow STOP during connect. — **partly fixed in v0.2.0 (Phase 1)** (channel/PendingIntents fixed; slow STOP during connect still open)
- Task 6: minor (deferred): failStart returns without startForeground after startForegroundService (possible DidNotStartInTime); publish() notify/stopForeground not runCatching-wrapped; stray "stopped" notification after STOP. — **fixed in v0.2.0 (Phase 1)**
- Task 7: minor (deferred): DropdownMenu not anchored in Box; old zips pile up in cacheDir; zipCaptures untested; refresh keyed on boolean edge.
- Task 7: minor (deferred): Box body not re-indented; autoRequested set before result.
- Task 8: minor (deferred): versionName from GITHUB_REF_NAME on non-tag runs (branch names, 'v' strip); guard contains("Release") also catches testReleaseUnitTest/lintRelease; ref_name interpolated in run:; versionCode reset hazard if workflow recreated.
- Final: parked — cross-instance STOP/START join gap — Ruling: real but softened by static run id + UI only offering Start after Ended("stopped"); owner checklist says wait for "Ended: stopped" — cost: rare overlap of old job's finally.
- Final: parked — failStart early return before runStartId=startId — Ruling: hard to reach (UI hides Start while running); Phase 1 one-liner — cost: service lingers until reaped.
- Final: parked — one transient multi failure pins ECU to single PIDs; double "cancelled" note if collector cancels on Ended; generic-error end note lost; no service tests — Ruling: acceptable for Phase 0, revisit Phase 1. — **partly fixed in v0.2.0 (Phase 1)** (one hiccup no longer pins single PIDs; the cancelled-note, end-note and service-test parts still open)

## Rulings made during the build
- Ruling: skip T1 Step 1 (repo exists, origin=github.com/TylerTrunzo/fit-logger); work on branch phase0-capture and push that branch so CI runs — owner authorized the repo — cost if wrong: none, branch can be deleted.
- Ruling: T4 additionally sends physical `0100` to each of 7E0–7E7 whose response header (req+8) did not answer the functional request; NO DATA/timeout there is normal — spec requires recording which ECUs answer — cost: ~8 extra requests at discovery.
- Ruling: T8 password file goes in the scratchpad dir (owner-openable), shared via SendUserFile; T8 pauses for the owner to add the GitHub secret (security-sensitive stop) — cost: a wait.
- Ruling: CI workflow triggers on push to any branch plus PRs, so feature-branch pushes get built.
- Ruling: Android SDK installed at /opt/android-sdk (env fit-logger allows dl.google.com). Implementers write gitignored local.properties `sdk.dir=/opt/android-sdk` and build :app locally (`./gradlew :app:assembleDebug`) — T6/T7 verification = local assembleDebug, CI as a second check by owner. Plan's "gate :app include" fallback not needed — cost if wrong: none.
- Ruling: .gitignore also ignores `.superpowers/`.
- Task 2: minor (deferred): late reply after Timeout desyncs next command; command() not serialized — Ruling: carry into Task 5 dispatch (drain stale input before each command + Mutex), since the poller relies on it. — **fixed in v0.2.0 (Phase 1)**
- Task 4: Ruling: ATSH left on last ECU after Discovery.run — Task 5 poller must set ATSH explicitly whenever it targets an ECU (carried into T5 dispatch).
- Task 6: Ruling: BluetoothSppTransport.read must be cancellable (blocking socket reads ignore coroutine cancellation, which would break ElmSession timeouts) — poll available() with short delay, close() unblocks — cost: tiny latency.
- Task 8: Ruling: implementer does Steps 1-3 + push only; NO tag. Password file in scratchpad. Tagging waits for (a) final review and (b) owner adding RELEASE_KEYSTORE_PASSWORD secret (security-sensitive stop).
