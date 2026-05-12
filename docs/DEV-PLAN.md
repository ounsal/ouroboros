# Ouroboros Dev Plan

Spec we build against. Source of truth for what we are building, how we
verify it works, and where each piece lives. If something is not in here,
it has not been formally agreed.

Last updated: 2026-05-12.

## 1. Vision

Three-tier architecture for a single user with two YuCheng smart rings:

```
[Ring] --BLE--> [Samsung phone] --REST over Tailscale--> [GPU server Postgres]
 sensors         Gemma agent +                            longitudinal store
                 local SQLite mirror
```

The phone is the always-on warm node. The ring is just sensors. The GPU
server is the cold store. The "wow" demo is the anomaly conversation loop:
a deviation in physiology triggers a phone notification asking for
context, captured in one tap, building a personal causal map nothing else
can produce.

## 2. Environments

| Env       | Where                  | Database         | Purpose                                          |
|-----------|------------------------|------------------|--------------------------------------------------|
| dev       | GPU Postgres           | my_app_dev_db    | Synthetic data; unit + integration tests          |
| prod      | GPU Postgres           | my_app_db        | Real ring data; scheduled syncs; daily readout    |
| emulator  | Windows laptop AVD     | --               | UI / logic / agent dev for the Android app        |
| phone     | Samsung Android        | --               | BLE, Gemma inference, notifications, real tests   |

The Python code points to dev or prod by a single env var, `RING_DB_NAME`.
The test suite refuses to run unless `RING_DB_NAME` resolves to a
`*_dev_*` database. Seed and reset scripts apply the same guardrail.

Synthetic data is in `dev/seed_dev_db.py` -- reproducible (seed=42), 21
days, one fake MAC `DE:V0:00:00:00:01`, with these baked-in edge cases:

- 3-day gap (mimics YuCheng-app-erase pattern)
- outlier short sleep night (~3h, 10 days ago)
- outlier long sleep night (~10.5h, 15 days ago)
- HRV crash day (7 days ago, RMSSD ~18ms vs baseline ~45ms)
- SpO2 dip episode (overnight 2 days ago, several 90-93% readings)

## 3. Test strategy

Three levels, increasing in cost:

**L1 -- Unit.** Pure logic, no DB, no network. Examples: BLE record parsing
(once ported to Python or Kotlin), anomaly z-score detector, sleep
regularity calculation. Runs in seconds. Required for every commit that
touches that logic.

**L2 -- Integration against dev DB.** Connects to `my_app_dev_db`,
exercises real SQL paths against seeded data. Examples: `morning.py`
readout, sync code, agent prompt context assembly. Runs in
seconds-to-minutes.

**L3 -- End-to-end.**
- *Python pipeline (laptop):* `RING_DB_NAME=my_app_dev_db python morning.py`
  produces a coherent readout against synthetic data. Edge cases must
  surface in the output.
- *Android (emulator):* full UI flow against a `RecordedBleSource`
  replaying a captured ring trace. No real BLE.
- *Android (phone):* real BLE, real Gemma, real notification. Manual run,
  checklist-based until automated.

## 4. Slice acceptance gates

Slices come from `PLAN.md`'s "Android peer-node initiative." Each slice
has explicit pre-conditions, scope, and acceptance tests. Slices ship in
order.

### Slice 0 -- Test scaffolding *(this work)*

**Pre-conditions:** none.

**Scope:**
- Dev DB provisioned (`my_app_dev_db`), `ring` schema mirrored from prod,
  pg_hba entry added.
- `dev/seed_dev_db.py` produces deterministic synthetic data + edge cases.
- pytest infrastructure with autouse safety gate (no prod accidents).
- `docs/DEV-PLAN.md` (this doc) and `docs/ANDROID-DEV.md` committed.
- `python morning.py` works end-to-end against the dev DB.

**Acceptance:**
- `RING_DB_NAME=my_app_dev_db pytest tests/` is green.
- `RING_DB_NAME=my_app_dev_db python morning.py` produces a sensible
  readout including the seeded edge cases (e.g., regularity reflects
  outliers; SpO2 dip flagged).

**Done when:** all of the above, committed, pushed.

### Slice 1 -- BLE parity on Android (HR only)

**Pre-conditions:** Slice 0 done. Android Studio + AVD installed. The
`BleSource` interface designed (see `docs/BLE-INTERFACE.md`). REST
sync contract drafted (see `docs/API.md`).

**Locked decisions (2026-05-12):**
- BLE library: **Kable** (Kotlin coroutines BLE) -- maps cleanly to the
  async Python collector we are porting.
- Local DB: **Room** -- modern Android default; column names mirror
  Postgres `ring.*` schema.
- Sync transport: **REST** against a new lightweight FastAPI service on
  the GPU server, in its own container (must not touch `catlo` per the
  global stability rule).
- Project layout: **monorepo** -- `android/` inside this repo. Package
  `com.ouroboros.ring`. minSdk 28 (Android 9), targetSdk 34 (Android 14).
- Gemma runtime choice deferred to Slice 4.

**Scope:**
- Kotlin Android app skeleton in `android/` (package `com.ouroboros.ring`).
- `BleSource` interface with two implementations:
  - `RealBleSource` (Kable-backed): scans for ring MAC, GATT connect,
    characteristic handshake, HR record pulls. Ports the relevant
    `ring_collector.py` code paths.
  - `RecordedBleSource`: replays a captured BLE trace. Enables 100%
    emulator dev for everything downstream of BLE.
- Local Room database with a `heart_rate` entity mirroring
  `ring.heart_rate` column names.
- Minimal UI: "last reading" screen.

**Acceptance:**
- Emulator run with `RecordedBleSource` produces heart_rate rows in local
  SQLite that match the recorded trace exactly.
- Phone run with `RealBleSource` produces rows that match a fresh
  `python sync_patient.py 07:35:00:01:F7:26` row-for-row within a 10-min
  capture window.

**Done when:** both acceptance tests pass, committed.

### Slice 2 -- Full record-type coverage on Android

**Pre-conditions:** Slice 1 done.

**Scope:** sleep, combined_health, temperature, hr_stream, sport. Mirrors
prod schema in local SQLite. Ports DataUnpack cases 2/4/6/8/9/30 to
Kotlin (canonical reference: `decompiled/com/yucheng/ycbtsdk/core/DataUnpack.java`).

**Acceptance:** parallel-run against Python collector for 7 days. Row
counts and key values match. Edge cases (gap nights, outlier sleep) round-trip.

**Done when:** parallel-run report is green, committed.

### Slice 3 -- Bidirectional sync to GPU Postgres

**Pre-conditions:** Slice 2 done. REST endpoint scaffolded on GPU server.

**Scope:** phone is the single writer for sensor rows; server is single
writer for derived/agent rows. Last-modified watermarks. Triggered on
home WiFi and on-demand.

**Acceptance:** detach phone WiFi for 24h, re-attach, verify both
directions converge with zero divergence on row counts and content
hashes.

**Done when:** convergence test green for two separate 24h cycles.

### Slice 4 -- Gemma morning readout on Android

**Pre-conditions:** Slice 3 done. Gemma 4 ~7B+ loaded via Google AI Edge.

**Scope:** replace `morning.py` UX with an on-device conversational
readout. Reads from local SQLite (not Postgres).

**Acceptance:** agent answers "what was my worst sleep this week and
why" with reasoning grounded in real data. Specific edge cases the
synthetic data exposes (the outlier night, the HRV crash) appear in the
narrative when prompted.

**Done when:** acceptance prompt passes against seeded data in
emulator (stubbed Gemma) AND against real data on phone (real Gemma).

### Slice 5 -- Anomaly conversation loop (the wow)

**Pre-conditions:** Slice 4 done. Foreground service permissions wired.

**Scope:** per-metric personal-baseline z-score detector running
continuously. On trigger: Gemma generates one context question, fires a
notification. User answers via tap chips (food/stress/alcohol/exercise/
other) plus optional voice or text. New `context_journal` table on phone
and Postgres.

**Acceptance:** real lived demo. A physiological deviation triggers, the
user answers within a minute, the morning readout the next day
integrates the tagged context.

**Done when:** five distinct deviations captured across one week with
zero false positives reaching the user.

### Slice 6 -- Agentic actions

**Post-MVP.** Calendar integration, DND during deep sleep, pre-meeting
HRV check. Out of scope until Slice 5 is green for two weeks.

## 5. Definition of done (every slice)

A slice is not done until:

- [ ] All L1 unit tests for new logic pass.
- [ ] L2 integration tests against dev DB pass.
- [ ] L3 acceptance test for the slice passes.
- [ ] Code committed and pushed to `ounsal/ouroboros`.
- [ ] DEV-PLAN.md updated if scope or acceptance changed.
- [ ] `PLAN.md` slice marked complete.

## 6. Out of scope (this initiative)

- Multi-user support.
- Cloud LLM (Gemma stays on-device).
- iOS app.
- Web dashboard.
- Body composition / BP / blood sugar / uric acid / lipids -- firmware
  fiction (see CLAUDE.md honesty gate).
- Long-term storage scaling beyond a single Postgres instance.

## 7. Conventions

- **Timezones.** Postgres session TZ is Berlin (CEST). Always pass
  TZ-aware datetimes from Python. Always
  `AT TIME ZONE 'America/New_York'` for display.
- **Credentials.** Never hardcode. Use `db.py` and `.env`. `.env` is
  gitignored.
- **DB safety.** Any script that writes must check `_dev` substring in
  the connected database name, unless it is part of the production
  pipeline (`sync_all.py`, etc.).
- **No emojis.** ASCII only in code, output, and docs.
- **Commit messages.** Imperative mood, why-first, no buzzwords. Each
  commit should be self-contained and revertable.

## 8. How to run things

```
# Seed the dev DB (idempotent; --reset clears prior dev MAC rows first)
RING_DB_NAME=my_app_dev_db python dev/seed_dev_db.py --reset

# Run the test suite (refuses to run outside _dev_ DB)
RING_DB_NAME=my_app_dev_db pytest

# Daily readout against seeded data
RING_DB_NAME=my_app_dev_db python morning.py

# Daily readout against real data (no env override needed)
python morning.py
```
