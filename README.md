# Ouroboros

Personal hardware data pipeline for YuCheng smart rings. BLE collector,
PostgreSQL store, daily readiness readout. Headed toward an Android peer-node
with an on-device Gemma agent for an anomaly-conversation loop.

## Status

Active development. Single-user, no cloud.

Currently in this repo:
- Python BLE collector (`ring_collector.py`) -- protocol reverse-engineered
  from the YuCheng SDK
- 3x/day Task Scheduler sync (Windows; `run_sync.bat` + `register_tasks.ps1`)
- Daily readiness readout (`morning.py`): sleep score, RHR, HRV, SpO2,
  readiness, anomalies, regularity
- Hardware capability audit (`capabilities.py`)

Next: Android peer-node, BLE collector ported to Kotlin, on-device Gemma 4
agent. Planning docs live locally, not yet published.

## Supported rings

| Model | MAC | Notes |
|-------|-----|-------|
| R11M F726 | `07:35:00:01:F7:26` | Has skin thermistor |
| R99 8CFB  | `07:35:00:03:8C:FB` | No thermistor |

## Setup

```
pip install -r requirements.txt
cp .env.example .env
# edit .env, set RING_DB_PASSWORD
```

## Usage

| Command | Purpose |
|---------|---------|
| `python morning.py`                | Daily readiness readout |
| `python sync_patient.py <MAC>`     | Sync a single ring |
| `python sync_all.py`               | Sync both rings (also runs 3x/day via Task Scheduler) |
| `python capabilities.py`           | Query each ring's capability bitfield |
| `powershell -ExecutionPolicy Bypass -File register_tasks.ps1` | Install/refresh scheduled tasks |

## Honest health gate

Anything claiming BP / blood sugar / body fat / uric acid / lipids is firmware
fiction. The hardware -- PPG (Goodix GH3018, multi-LED), 3-axis accelerometer,
skin thermistor on R11M only -- cannot measure these. They are not stored.

## Re-decompiling the YuCheng SDK

See `DECOMPILING.md`. The decompiled output is not checked in.

## License

Unlicensed, private. Not for redistribution.
