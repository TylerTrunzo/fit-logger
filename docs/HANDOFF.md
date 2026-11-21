# Fit Logger — handoff (read this first in a new session)

Last updated 2026-11-21, end of Phase 0.

## What this is
An Android app (Kotlin) for the owner's **2019 Honda Fit** that logs as much real OBD-II data as
possible through an **OBDLink MX+** (Bluetooth Classic) on a **Motorola Edge 70** (Wi-Fi only, no
cellular; travels with the owner on battery). Data is exported for AI analysis outside the app and
will later be merged with the owner's ChatGPT master spreadsheet (maintenance, fuel-ups, odometer)
into one dataset. No AI inside the app. iPhone is out of scope.

## Read next
1. `docs/superpowers/specs/2026-11-21-fit-obd-logger-design.md` — the approved design (goals,
   anti-goals, data model, phases, agreed follow-ons).
2. `docs/superpowers/phase0-findings.md` — what the real car does (29-bit CAN, ECU `18DAF10E`,
   40 PIDs, ~117 values/s, PIDs 55/56 are 1 byte).
3. `docs/superpowers/plans/2026-11-21-phase1-v1-build.md` — **next plan to execute**: 1A + 1B + 1C
   in one build, released once as v0.2.0 (replaces the earlier 1A-only plan; awaiting owner approval).
4. `docs/superpowers/phase0-followups.md` — known small issues and earlier rulings.

## State
- `main` holds Phase 0 plus fixes, app **v0.1.4**, installed on the owner's phone and working:
  connects, discovers, polls everything, saves a raw transcript, on-screen log viewer, "Save logs to
  Downloads".
- Owner decisions after reviewing the master workbook are at the end of the spec (metric exports,
  workbook-matching sheets, optional odometer entry, one release).
- Roadmap: 1A trip recording → 1B hands-free start → 1C exports (single Excel workbook + full zip +
  README) and automatic backups with restore → warnings, weather backfill, trip tags → Phase 2 Honda
  enhanced data (verified codes only) → Phase 3+ phone sensors → master-spreadsheet integration.

## Owner preferences
- Plain language; the owner is not a developer. Explain what to tap.
- Prefers "a fresh helper per step" (subagent-driven development) for building plans.
- Wants maximum real data; never fake or estimated readings presented as data.
- Gets files to/from the phone via a computer and USB (no GitHub login on the phone). Uploads zips
  and screenshots into the chat.

## Build and release
- Cloud environment **fit-logger** allows `dl.google.com`; its setup script installs the Android SDK
  at `/opt/android-sdk` and writes `local.properties`. Build: `./gradlew :obd-core:test
  :app:testDebugUnitTest :app:assembleDebug`.
- Signing: keystore `release/fitlogger-release.jks` (alias `fitlogger`); password is the GitHub
  Actions secret `RELEASE_KEYSTORE_PASSWORD` (owner also has it). Never regenerate the key.
- versionCode is derived from the version (`0.1.4` → 104). `APP_VERSION=x.y.z` or a `vX.Y.Z` tag sets it.
- This session cannot push tags or delete remote branches (proxy refuses). Releases: the owner
  creates the release/tag `vX.Y.Z` in the GitHub web UI, which triggers `.github/workflows/release.yml`
  to build the signed APK. Alternatively build locally with the password and hand the APK to the owner.
- Stale remote branches `phase0-capture` and `fix/v0.1.1-diagnostics` can be deleted by the owner.

## Hard rules (from the spec)
- Read-only toward the car: only modes 01, 03, 06, 07, 09, 0A plus AT/ST adapter commands; the
  guard in `ElmSession` enforces it. Never clear codes.
- Store SI/native units; convert only for display/export.
- Every update must install over the old version (same key, higher versionCode, no destructive DB
  migrations).
