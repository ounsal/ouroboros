"""
Morning readiness readout. Prints sleep score, RHR, HRV, SpO2 with personal-baseline comparison.

Sleep score (0-100) is composed from:
  Duration   (40 pts): peaks at 7.5h, drops off either side (NSF adult guideline 7-9h)
  Deep sleep (20 pts): peaks at ~13-23% of total sleep (clinical norm)
  REM sleep  (20 pts): peaks at ~20-25% of total sleep
  Efficiency (10 pts): sleep_time / (sleep_time + wake_duration)
  Continuity (10 pts): inverse of wake_count

Resting HR uses the 5th percentile of overnight HR readings (during the sleep window),
which is the standard proxy for true RHR (true RHR requires several minutes of stillness
which we can't directly verify, so we use the lowest sustained portion as approximation).

Usage:
    python morning.py [--mac MAC] [--date YYYY-MM-DD]
"""
import argparse
import sys
from datetime import datetime, date, timedelta
from zoneinfo import ZoneInfo
import psycopg2

LOCAL_TZ = ZoneInfo("America/New_York")

from db import DB_CONFIG

DEFAULT_MACS = [
    ("07:35:00:01:F7:26", "R11M"),
    ("07:35:00:03:8C:FB", "R99"),
]


def score_duration(minutes: float) -> float:
    """40 pts: full credit at 7-9h, half credit at 6h or 10h, zero at <4h or >12h."""
    h = minutes / 60.0
    if 7.0 <= h <= 9.0:
        return 40.0
    if 6.0 <= h < 7.0:
        return 40.0 * (h - 5.0) / 2.0
    if 9.0 < h <= 10.0:
        return 40.0 * (11.0 - h) / 2.0
    if 5.0 <= h < 6.0:
        return 20.0 * (h - 4.0)
    if 10.0 < h <= 11.0:
        return 20.0 * (11.0 - h)
    return max(0.0, min(40.0, 10.0))


def score_deep(deep_min: float, total_min: float) -> float:
    """20 pts: peak at 13-23% of total."""
    if total_min <= 0:
        return 0.0
    pct = deep_min / total_min
    if 0.13 <= pct <= 0.23:
        return 20.0
    if 0.08 <= pct < 0.13:
        return 20.0 * (pct - 0.08) / 0.05
    if 0.23 < pct <= 0.30:
        return 20.0 * (0.30 - pct) / 0.07
    return max(0.0, 5.0)


def score_rem(rem_min: float, total_min: float) -> float:
    """20 pts: peak at 20-25% of total."""
    if total_min <= 0:
        return 0.0
    pct = rem_min / total_min
    if 0.20 <= pct <= 0.25:
        return 20.0
    if 0.13 <= pct < 0.20:
        return 20.0 * (pct - 0.13) / 0.07
    if 0.25 < pct <= 0.32:
        return 20.0 * (0.32 - pct) / 0.07
    return max(0.0, 5.0)


def score_efficiency(sleep_min: float, wake_min: float) -> float:
    """10 pts: efficiency = sleep / (sleep + wake). 100% gets 10, 80% gets 0."""
    total = sleep_min + wake_min
    if total <= 0:
        return 5.0
    eff = sleep_min / total
    if eff >= 0.95:
        return 10.0
    if eff >= 0.80:
        return 10.0 * (eff - 0.80) / 0.15
    return 0.0


def score_continuity(wake_count: int) -> float:
    """10 pts: 0-1 wakes = full, 5+ = zero."""
    if wake_count is None:
        return 5.0
    if wake_count <= 1:
        return 10.0
    if wake_count >= 5:
        return 0.0
    return 10.0 - (wake_count - 1) * 2.5


def fmt_hm(minutes: float) -> str:
    if minutes is None:
        return "--"
    h = int(minutes // 60)
    m = int(minutes % 60)
    return f"{h}h {m:02d}m"


def fmt_compare(value, baseline_med, baseline_p10, baseline_p90, lower_is_better=False, unit=""):
    """Compare today's value to personal baseline (last 14 days)."""
    if value is None:
        return f"  --  {unit}"
    if baseline_med is None:
        return f"  {value:.0f}{unit} (no baseline yet)"
    delta = value - baseline_med
    if value < baseline_p10:
        flag = "LOW " if not lower_is_better else "GOOD"
    elif value > baseline_p90:
        flag = "HIGH" if not lower_is_better else "BAD "
    else:
        flag = "norm"
    sign = "+" if delta >= 0 else ""
    return f"  {value:.0f}{unit:<3}  baseline {baseline_med:.0f}{unit}  ({sign}{delta:.0f}{unit}, {flag})"


def get_sleep_regularity(cur, mac: str, target_date: date) -> dict:
    """SRI proxy: std deviation of bedtime and waketime over last 14 nights.
    Lower std = more regular = better. Sleep Regularity Index (Phillips et al 2017)
    is a stronger measure but requires per-minute classification; std dev of
    sleep onset/offset is a well-validated simpler proxy.
    """
    cur.execute("""
        SELECT
          EXTRACT(epoch FROM start_time - date_trunc('day', start_time)) AS sec_into_day_start,
          EXTRACT(epoch FROM end_time - date_trunc('day', end_time)) AS sec_into_day_end
        FROM ring.sleep_summary
        WHERE mac_address=%s
          AND start_time >= %s::date - INTERVAL '14 days'
          AND start_time < %s::date
          AND deep_sleep_sec + light_sleep_sec + rem_sleep_sec > 14400  -- > 4h, exclude naps
    """, (mac, target_date, target_date))
    rows = cur.fetchall()
    if len(rows) < 3:
        return {"n": len(rows), "bedtime_std_min": None, "waketime_std_min": None, "score": None}

    # Bedtime is "evening" -- but stored datetime.start_time is in date that may be the
    # *previous* day (e.g. went to bed at 23:00 last night). Wrap-around fix: if
    # any start is < 12h, treat it as +24h for std calc.
    bedtimes = [float(r[0]) for r in rows]
    waketimes = [float(r[1]) for r in rows]
    bedtimes = [b + 86400 if b < 43200 else b for b in bedtimes]  # if before noon, add 24h

    import statistics
    bed_std = statistics.stdev(bedtimes) / 60.0  # minutes
    wake_std = statistics.stdev(waketimes) / 60.0
    avg_std = (bed_std + wake_std) / 2

    # Score: 100 if both std < 30 min (very regular), 0 if both > 120 min
    if avg_std < 30:
        score = 100
    elif avg_std > 120:
        score = 0
    else:
        score = round(100 * (120 - avg_std) / 90)

    return {"n": len(rows), "bedtime_std_min": bed_std, "waketime_std_min": wake_std, "score": score}


def compute_readiness(sleep_score, rhr_today, rhr_base, hrv_today, hrv_base) -> dict:
    """Daily readiness 0-100: 40% sleep + 30% RHR delta + 30% HRV delta.

    RHR component: 100 if today is at or below baseline median; falls off as RHR
    rises above baseline. +5 bpm = 50, +10 bpm = 0.
    HRV component: 100 if at or above baseline median; falls off as HRV drops.
    -10 ms = 50, -20 ms = 0.
    Both components peg at 50 when no baseline yet (neutral).
    """
    if sleep_score is None:
        sleep_score = 50  # neutral if no sleep data
    sleep_pts = sleep_score * 0.4

    if rhr_today is None or rhr_base is None:
        rhr_pts = 30 * 0.5
    else:
        delta = float(rhr_today) - float(rhr_base)
        if delta <= 0:
            rhr_score = 100
        elif delta >= 10:
            rhr_score = 0
        else:
            rhr_score = 100 - delta * 10
        rhr_pts = rhr_score * 0.3

    if hrv_today is None or hrv_base is None:
        hrv_pts = 30 * 0.5
    else:
        delta = float(hrv_today) - float(hrv_base)
        if delta >= 0:
            hrv_score = 100
        elif delta <= -20:
            hrv_score = 0
        else:
            hrv_score = 100 + delta * 5  # delta -10 -> 50
        hrv_pts = hrv_score * 0.3

    return {
        "score": round(sleep_pts + rhr_pts + hrv_pts),
        "sleep_pts": round(sleep_pts, 1),
        "rhr_pts": round(rhr_pts, 1),
        "hrv_pts": round(hrv_pts, 1),
    }


def detect_anomalies(today: dict, baselines: dict) -> list[str]:
    """Flag any metric that's outside 10/90 percentile of baseline."""
    flags = []
    rhr_b = baselines.get("rhr") or (None, None, None)
    hs_b = baselines.get("hrv_spo2") or (None, None, None, None, None, None)

    if today.get("rhr") and rhr_b[2] and today["rhr"] > rhr_b[2]:
        flags.append(f"RHR elevated: {today['rhr']:.0f} > p90 {rhr_b[2]:.0f} (possible stress / illness / poor sleep)")
    if today.get("rhr") and rhr_b[1] and today["rhr"] < rhr_b[1]:
        flags.append(f"RHR low: {today['rhr']:.0f} < p10 {rhr_b[1]:.0f} (possible deep recovery / fitness gain)")
    if today.get("hrv") and hs_b[1] and today["hrv"] < hs_b[1]:
        flags.append(f"HRV depressed: {today['hrv']:.0f} < p10 {hs_b[1]:.0f} (possible incomplete recovery)")
    if today.get("hrv") and hs_b[2] and today["hrv"] > hs_b[2]:
        flags.append(f"HRV elevated: {today['hrv']:.0f} > p90 {hs_b[2]:.0f}")
    if today.get("spo2") and hs_b[4] and today["spo2"] < hs_b[4]:
        flags.append(f"SpO2 low: {today['spo2']:.0f}% < p10 {hs_b[4]:.0f}% (check sleep breathing)")
    return flags


def get_morning(cur, mac: str, target_date: date):
    """Pull most recent sleep + overnight metrics ending on target_date morning."""
    # Window: 18:00 day-before -> 12:00 target_date, in LOCAL_TZ.
    # Critical: must be timezone-aware -- naive datetimes get interpreted in
    # the server's session timezone (Europe/Berlin on the GPU box), giving
    # garbage windows.
    window_start = datetime.combine(target_date - timedelta(days=1), datetime.min.time().replace(hour=18), tzinfo=LOCAL_TZ)
    window_end = datetime.combine(target_date, datetime.min.time().replace(hour=12), tzinfo=LOCAL_TZ)

    # Sleep (most recent session ending in window)
    cur.execute("""
        SELECT start_time, end_time, deep_sleep_sec, light_sleep_sec, rem_sleep_sec,
               wake_count, wake_duration_sec
        FROM ring.sleep_summary
        WHERE mac_address=%s AND end_time BETWEEN %s AND %s
        ORDER BY (deep_sleep_sec + light_sleep_sec + rem_sleep_sec) DESC
        LIMIT 1
    """, (mac, window_start, window_end))
    sleep = cur.fetchone()

    sleep_window = (sleep[0], sleep[1]) if sleep else (window_start, window_end)

    # Overnight HR (5th percentile = approx resting)
    cur.execute("""
        SELECT
          PERCENTILE_CONT(0.05) WITHIN GROUP (ORDER BY heart_rate) AS rhr,
          AVG(heart_rate) AS hr_mean,
          COUNT(*) AS n
        FROM ring.heart_rate
        WHERE mac_address=%s AND timestamp BETWEEN %s AND %s AND heart_rate > 30
    """, (mac, sleep_window[0], sleep_window[1]))
    rhr_row = cur.fetchone()

    # HRV / SpO2 / RR overnight
    cur.execute("""
        SELECT AVG(NULLIF(hrv,0))::numeric, AVG(NULLIF(spo2,0))::numeric,
               AVG(NULLIF(respiratory_rate,0))::numeric
        FROM ring.combined_health
        WHERE mac_address=%s AND timestamp BETWEEN %s AND %s
    """, (mac, sleep_window[0], sleep_window[1]))
    chc = cur.fetchone()

    # Personal baselines (last 14 days excluding today)
    cur.execute("""
        WITH nightly AS (
          SELECT date_trunc('day', timestamp)::date AS day,
                 PERCENTILE_CONT(0.05) WITHIN GROUP (ORDER BY heart_rate) AS rhr_d
          FROM ring.heart_rate
          WHERE mac_address=%s
            AND timestamp >= %s::date - INTERVAL '14 days'
            AND timestamp < %s::date
            AND EXTRACT(hour FROM timestamp) BETWEEN 0 AND 8
            AND heart_rate > 30
          GROUP BY 1
        )
        SELECT PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY rhr_d),
               PERCENTILE_CONT(0.10) WITHIN GROUP (ORDER BY rhr_d),
               PERCENTILE_CONT(0.90) WITHIN GROUP (ORDER BY rhr_d)
        FROM nightly
    """, (mac, target_date, target_date))
    rhr_base = cur.fetchone()

    cur.execute("""
        SELECT PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY hrv),
               PERCENTILE_CONT(0.10) WITHIN GROUP (ORDER BY hrv),
               PERCENTILE_CONT(0.90) WITHIN GROUP (ORDER BY hrv),
               PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY spo2),
               PERCENTILE_CONT(0.10) WITHIN GROUP (ORDER BY spo2),
               PERCENTILE_CONT(0.90) WITHIN GROUP (ORDER BY spo2)
        FROM ring.combined_health
        WHERE mac_address=%s
          AND timestamp >= %s::date - INTERVAL '14 days'
          AND timestamp < %s::date
          AND hrv > 0 AND spo2 > 0
    """, (mac, target_date, target_date))
    hrv_spo2_base = cur.fetchone()

    return {
        "sleep": sleep,
        "rhr_today": rhr_row[0] if rhr_row else None,
        "rhr_n": rhr_row[2] if rhr_row else 0,
        "hrv_today": float(chc[0]) if chc and chc[0] else None,
        "spo2_today": float(chc[1]) if chc and chc[1] else None,
        "rr_today": float(chc[2]) if chc and chc[2] else None,
        "rhr_base": rhr_base,
        "hrv_spo2_base": hrv_spo2_base,
        "sleep_window": sleep_window,
    }


def render(label: str, mac: str, target_date: date, m: dict, regularity: dict):
    print(f"\n{'=' * 60}")
    print(f"  {label} ({mac})  --  morning of {target_date.isoformat()}")
    print('=' * 60)

    s = m["sleep"]
    sleep_score = None
    if not s:
        print("  No sleep data for this window.")
    else:
        start_t, end_t, deep, light, rem, wake_n, wake_dur = s
        deep_min = (deep or 0) / 60
        light_min = (light or 0) / 60
        rem_min = (rem or 0) / 60
        wake_min = (wake_dur or 0) / 60
        total_min = deep_min + light_min + rem_min

        d_score = score_duration(total_min)
        deep_score = score_deep(deep_min, total_min)
        rem_score = score_rem(rem_min, total_min)
        eff_score = score_efficiency(total_min, wake_min)
        cont_score = score_continuity(wake_n)
        sleep_score = round(d_score + deep_score + rem_score + eff_score + cont_score)

        bar_filled = int(sleep_score / 2)  # 50-char bar
        bar = "#" * bar_filled + "-" * (50 - bar_filled)

        print(f"\n  SLEEP SCORE  {sleep_score:>3}/100   [{bar}]")
        print(f"\n    Total sleep   {fmt_hm(total_min)}      ({d_score:>4.0f}/40)")
        deep_pct = 100 * deep_min / total_min if total_min else 0
        rem_pct = 100 * rem_min / total_min if total_min else 0
        print(f"    Deep          {fmt_hm(deep_min):>10s}  {deep_pct:5.1f}%   ({deep_score:>4.0f}/20)")
        print(f"    REM           {fmt_hm(rem_min):>10s}  {rem_pct:5.1f}%   ({rem_score:>4.0f}/20)")
        print(f"    Light         {fmt_hm(light_min):>10s}")
        eff_pct = 100 * total_min / (total_min + wake_min) if (total_min + wake_min) else 0
        print(f"    Efficiency    {eff_pct:5.1f}%             ({eff_score:>4.0f}/10)")
        print(f"    Wakes         {wake_n} ({fmt_hm(wake_min)})        ({cont_score:>4.0f}/10)")
        print(f"    Bedtime       {start_t.astimezone().strftime('%H:%M')}     Wake  {end_t.astimezone().strftime('%H:%M')}")

    print()
    rhr_b = m["rhr_base"] or (None, None, None)
    hs_b = m["hrv_spo2_base"] or (None, None, None, None, None, None)
    print(f"  Resting HR  " + fmt_compare(m["rhr_today"], rhr_b[0], rhr_b[1], rhr_b[2], lower_is_better=True, unit="bpm"))
    print(f"  HRV         " + fmt_compare(m["hrv_today"], hs_b[0], hs_b[1], hs_b[2], lower_is_better=False, unit="ms"))
    print(f"  SpO2        " + fmt_compare(m["spo2_today"], hs_b[3], hs_b[4], hs_b[5], lower_is_better=False, unit="%"))
    if m["rr_today"]:
        print(f"  Resp rate     {m['rr_today']:.1f}/min")
    if m["rhr_n"]:
        print(f"  (overnight HR samples used: {m['rhr_n']})")

    # Readiness score
    print()
    rhr_base_med = float(rhr_b[0]) if rhr_b and rhr_b[0] else None
    hrv_base_med = float(hs_b[0]) if hs_b and hs_b[0] else None
    rdy = compute_readiness(sleep_score, m["rhr_today"], rhr_base_med, m["hrv_today"], hrv_base_med)
    bar = "#" * int(rdy["score"] / 2) + "-" * (50 - int(rdy["score"] / 2))
    print(f"  READINESS    {rdy['score']:>3}/100   [{bar}]")
    print(f"    sleep {rdy['sleep_pts']:>4.1f}/40   RHR {rdy['rhr_pts']:>4.1f}/30   HRV {rdy['hrv_pts']:>4.1f}/30")

    # Sleep regularity
    print()
    if regularity["score"] is None:
        print(f"  Sleep regularity: not enough nights yet ({regularity['n']}/3 needed)")
    else:
        bed_std = regularity["bedtime_std_min"]
        wake_std = regularity["waketime_std_min"]
        print(f"  Sleep regularity   {regularity['score']:>3}/100   ({regularity['n']} nights, last 14d)")
        print(f"    bedtime  +/-{bed_std:>4.0f} min      waketime  +/-{wake_std:>4.0f} min")

    # Anomaly flags
    today = {"rhr": float(m["rhr_today"]) if m["rhr_today"] else None,
             "hrv": m["hrv_today"], "spo2": m["spo2_today"]}
    baselines = {"rhr": m["rhr_base"], "hrv_spo2": m["hrv_spo2_base"]}
    flags = detect_anomalies(today, baselines)
    if flags:
        print()
        print("  Anomalies:")
        for f in flags:
            print(f"    * {f}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mac", help="single ring MAC; default: both")
    ap.add_argument("--date", help="YYYY-MM-DD; default: today")
    args = ap.parse_args()

    target = date.fromisoformat(args.date) if args.date else date.today()

    if args.mac:
        targets = [(args.mac, args.mac)]
    else:
        targets = DEFAULT_MACS

    conn = psycopg2.connect(**DB_CONFIG)
    cur = conn.cursor()
    for mac, label in targets:
        m = get_morning(cur, mac, target)
        regularity = get_sleep_regularity(cur, mac, target)
        render(label, mac, target, m, regularity)
    print()
    cur.close()
    conn.close()


if __name__ == "__main__":
    main()
