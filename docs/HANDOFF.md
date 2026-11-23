# Fit Logger — handoff (read this first in a new session)

Last updated 2026-11-22: the v1 build (Phase 1A + 1B + 1C) is done on branch `claude/bold-ritchie-hmphej`, not yet released.

## What this is
An Android app (Kotlin) for the owner's **2019 Honda Fit** that logs as much real OBD-II data as
possible through an **OBDLink MX+** (Bluetooth Classic) on a **Motorola Edge 70** (Wi-Fi only, no
cellular; travels with the owner on battery). Data is exported for AI analysis outside the app and
will later be merged with the owner's ChatGPT master spreadsheet (maintenance, fuel-ups, odometer)
into one dataset. No AI inside the app. iPhone is out of scope.

## Read next
0. `docs/superpowers/specs/2026-11-23-v030-design.md` — **current work**: the v0.3.0 design, awaiting owner approval; then the plan. Decisions behind it: `2026-11-23-v030-decisions.md`.
0b. `docs/superpowers/v0.2.1-backlog.md` — agreed items for the next small update (planned, not started).
1. `docs/superpowers/specs/2026-11-21-fit-obd-logger-design.md` — the approved design (goals,
   anti-goals, data model, phases, agreed follow-ons).
2. `docs/superpowers/phase0-findings.md` — what the real car does (29-bit CAN, ECU `18DAF10E`,
   40 PIDs, ~117 values/s, PIDs 55/56 are 1 byte).
3. `docs/superpowers/plans/2026-11-21-phase1-v1-build.md` — the v1 plan (1A + 1B + 1C in one
   build, released once as v0.2.0). **Done**: all 16 tasks built, reviewed and fixed.
4. `docs/superpowers/v0.2.0-owner-checklist.md` — what the owner does to install and test v0.2.0.
5. `docs/superpowers/v1-known-issues.md` — small known issues left in v1, by area.
6. `docs/superpowers/phase0-followups.md` — Phase 0 issues and rulings (the ones fixed in v1 are marked).

## State
- `main` holds Phase 0 plus fixes, app **v0.1.4**, installed on the owner's phone and working:
  connects, discovers, polls everything, saves a raw transcript, on-screen log viewer, "Save logs to
  Downloads". Its data is Phase 0 capture only: nothing to migrate into v0.2.0.
- Branch `claude/bold-ritchie-hmphej` holds **v1** (1A trip recording, 1B hands-free start, 1C Excel
  workbook / zip exports, automatic backups with restore). All unit tests pass and the debug APK
  builds. **Not released yet**: no signed v0.2.0 APK and no tag exist. The branch still has to be
  merged into `main` (or released from the branch) by the owner.
- Owner decisions after reviewing the master workbook are at the end of the spec (metric exports,
  workbook-matching sheets, optional odometer entry, one release).
- Roadmap: 1A trip recording → 1B hands-free start → 1C exports (single Excel workbook + full zip +
  README) and automatic backups with restore (**all built, v0.2.0**) → warnings, weather backfill, trip
  tags → Phase 2 Honda enhanced data (verified codes only) → Phase 3+ phone sensors →
  master-spreadsheet integration.

## Next
1. Release v0.2.0 (see "Build and release") and have the owner work through
   `docs/superpowers/v0.2.0-owner-checklist.md`. Compare the owner's Excel export (OBD Vehicle Health
   sheet) against the master workbook's layout; fix what the first drives show.
2. Then plan the next step: warnings, weather backfill, trip tags.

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
- versionCode is derived from the version (`0.1.4` → 104, `0.2.0` → 200). `APP_VERSION=x.y.z` or a
  `vX.Y.Z` tag sets it.
- **To release v0.2.0**: the owner opens the repository on GitHub → Releases → "Draft a new release",
  creates the tag `v0.2.0` on the branch to release (merge `claude/bold-ritchie-hmphej` into `main`
  first, or pick the branch as the target) and publishes it. `.github/workflows/release.yml` then
  builds the signed APK (versionCode 200 from the tag) and attaches it to the release.
- Gradle auto-installed **Build-Tools 35** into `/opt/android-sdk` during the v1 build. The
  environment setup script may want to preinstall it so a fresh session does not download it.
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
