# Ouroboros sync API

REST contract between the Android app (`com.ouroboros.ring`) and the
sync service running on the GPU server. Used in Slice 3 and beyond.

This is a spec, not an implementation. The service does not exist yet.

## Where it runs

- **Host:** GPU server (Tailscale `100.108.175.102`).
- **Container:** **new**, dedicated. Not `catlo` -- the global stability
  rule (no `docker restart catlo`) makes adding routes to that container
  risky. The new container is small (FastAPI + uvicorn + asyncpg) and
  can be restarted freely.
- **Bind:** Tailscale interface only. Never public. No external port.
- **Port:** TBD; suggest `8088`.

## Versioning

All paths prefixed with `/v1/`. Breaking changes get `/v2/` and run
side-by-side until clients migrate.

## Auth

Single-user. Static bearer token in `Authorization: Bearer <token>`.
Token is generated once, stored on phone in encrypted shared prefs and
on server in env var. No refresh, no rotation -- if compromised, rotate
manually.

The `GET /v1/health` endpoint is the only unauthenticated one.

## Encoding and conventions

- **Body format:** JSON.
- **Datetimes:** ISO-8601 UTC with explicit `Z` (e.g. `2026-05-12T14:23:00Z`).
  Phone sends UTC; server stores `timestamp with time zone` (no
  conversion required). Display conversion to `America/New_York` is a
  client concern.
- **MAC addresses:** plain strings, lowercase hex with `:` separators.
- **Idempotency:** all POST upserts are idempotent by natural key
  (`mac_address`, `timestamp`). Resending the same payload returns the
  same result with `inserted: 0, ignored: N`.

## Endpoints

### Health

`GET /v1/health` (no auth)

Liveness probe. Returns `{"status":"ok","db":"reachable"|"unreachable"}`.

### Sensor push (phone -> server)

`POST /v1/sensor/<table>`

`<table>` is one of: `heart_rate`, `sleep_summary`, `sleep_segments`,
`combined_health`, `temperature`, `sport`, `blood_pressure`.

Body: JSON array of row objects. Field names exactly match the Postgres
`ring.<table>` columns (snake_case). Example for `heart_rate`:

```json
[
  {"mac_address":"07:35:00:01:f7:26","timestamp":"2026-05-12T14:23:00Z","heart_rate":62,"mode":0},
  {"mac_address":"07:35:00:01:f7:26","timestamp":"2026-05-12T14:38:00Z","heart_rate":64,"mode":0}
]
```

Server runs a single SQL with `execute_values` + `ON CONFLICT (mac_address,
timestamp) DO NOTHING` (or table-equivalent unique key).

Response:
```json
{"inserted": 1, "ignored": 1}
```

Limits: max 1000 rows per request. Server returns `413 Payload Too Large`
above that.

### Sensor pull (server -> phone)

`GET /v1/sensor/<table>?mac=<mac>&since=<iso>&limit=<n>`

Watermark-based pull. Returns rows in this table for this MAC where
`synced_at > since`, ordered ascending. Default `limit=1000`.

Response:
```json
{
  "rows": [ ... same shape as push ... ],
  "next_since": "2026-05-12T14:23:01Z",
  "complete": true
}
```

`complete: false` means hit the limit; client should re-issue with
`since=next_since` until `complete: true`.

### Device info

`POST /v1/device_info`

Body: `{"mac_address": "...", "device_name": "...", "firmware_version": "..."}`.

Server upserts; sets `last_sync = NOW()`.

### Context journal (Slice 5)

`POST /v1/context_journal`

The anomaly-conversation loop endpoint. New table `ring.context_journal`:
```
mac_address  text
anomaly_at   timestamptz   -- when the physiological deviation occurred
captured_at  timestamptz   -- when the user answered
metric       text          -- 'hrv' | 'rhr' | 'spo2' | 'sleep' | ...
deviation    text          -- 'crash' | 'spike' | 'low' | 'high' | 'irregular'
chips        text[]        -- selected tags (food, alcohol, stress, exercise, other)
note         text          -- optional free text or voice transcript
```

Body matches column names.

### Personal baselines

`GET /v1/baselines/<mac>?metric=<hrv|rhr|spo2>&days=<n>`

Server computes the rolling baseline (median, p10, p90) over the last
`days` days for this MAC and metric. Returns:

```json
{"metric":"hrv","days":14,"median":42,"p10":31,"p90":54,"n_samples":312}
```

Phone uses this to do client-side anomaly detection without holding the
full history in local SQLite.

## Status codes

| Code | Meaning |
|------|---------|
| 200  | OK, response has a body |
| 204  | OK, push accepted, no body |
| 400  | Malformed body |
| 401  | Missing or bad auth |
| 404  | Unknown table or MAC |
| 413  | Payload too large (>1000 rows) |
| 500  | Server error |

## Error body

Errors return JSON:
```json
{"error":"...short stable code...","detail":"...human-readable..."}
```

Examples: `bad_timestamp`, `unknown_table`, `auth_required`.

## Open questions (defer to Slice 3)

- Compression: gzip request bodies? Skip unless we see real bandwidth
  pressure.
- Retry semantics on phone: exponential backoff with idempotency makes
  this safe; spec a max-retries policy in the phone code.
- Migration path if a column is added: phone sends extra fields, server
  ignores unknown columns. Already the FastAPI default behaviour if
  we use Pydantic with `model_config = ConfigDict(extra='ignore')`.
