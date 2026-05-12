"""Floor-level sanity checks. If these fail nothing downstream will work."""


def test_targeting_dev_database(cur):
    cur.execute("SELECT current_database()")
    name = cur.fetchone()[0]
    assert "_dev" in name, f"connected to {name!r}; expected a _dev_ database"


def test_ring_schema_present(cur):
    cur.execute(
        "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'ring'"
    )
    n = cur.fetchone()[0]
    assert n >= 10, f"expected >= 10 ring tables, got {n}"


def test_seeded_sleep_data_exists(cur, dev_mac):
    cur.execute(
        "SELECT count(*) FROM ring.sleep_summary WHERE mac_address = %s", (dev_mac,)
    )
    n = cur.fetchone()[0]
    assert n >= 14, (
        f"expected >= 14 seeded sleep_summary rows for {dev_mac}, got {n}. "
        "Did you run `python dev/seed_dev_db.py --reset`?"
    )


def test_seeded_edge_cases_present(cur, dev_mac):
    """The seed script promises specific edge cases. Verify they made it in."""
    # short-sleep night (< 4h)
    cur.execute(
        """SELECT count(*) FROM ring.sleep_summary
           WHERE mac_address = %s
             AND (deep_sleep_sec + light_sleep_sec + rem_sleep_sec) < 14400""",
        (dev_mac,),
    )
    assert cur.fetchone()[0] >= 1, "expected at least one short-sleep edge case"

    # long-sleep night (> 9.5h)
    cur.execute(
        """SELECT count(*) FROM ring.sleep_summary
           WHERE mac_address = %s
             AND (deep_sleep_sec + light_sleep_sec + rem_sleep_sec) > 34200""",
        (dev_mac,),
    )
    assert cur.fetchone()[0] >= 1, "expected at least one long-sleep edge case"

    # HRV crash: at least a few hours of HRV < 25ms
    cur.execute(
        """SELECT count(*) FROM ring.combined_health
           WHERE mac_address = %s AND hrv < 25""",
        (dev_mac,),
    )
    assert cur.fetchone()[0] >= 6, "expected HRV crash edge case (>=6 hours of HRV<25)"

    # SpO2 dip: at least a few readings below 95%
    cur.execute(
        """SELECT count(*) FROM ring.combined_health
           WHERE mac_address = %s AND spo2 < 95""",
        (dev_mac,),
    )
    assert cur.fetchone()[0] >= 2, "expected SpO2 dip edge case"
