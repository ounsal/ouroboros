"""Shared pytest fixtures.

The whole test suite refuses to run against a non-dev database -- the
`require_dev_db` fixture is autouse and skips any test that would touch
production data.
"""
import sys
from pathlib import Path

import psycopg2
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from db import DB_CONFIG  # noqa: E402


DEV_MAC = "DE:V0:00:00:00:01"


@pytest.fixture(scope="session", autouse=True)
def require_dev_db() -> None:
    """Hard floor: every test session must target a *_dev_* database."""
    name = DB_CONFIG["dbname"]
    if "_dev" not in name:
        pytest.exit(
            f"REFUSING to run tests against {name!r}; "
            "set RING_DB_NAME to a _dev_ database (e.g. my_app_dev_db).",
            returncode=2,
        )


@pytest.fixture(scope="session")
def conn():
    c = psycopg2.connect(**DB_CONFIG)
    yield c
    c.close()


@pytest.fixture()
def cur(conn):
    c = conn.cursor()
    yield c
    c.close()


@pytest.fixture(scope="session")
def dev_mac() -> str:
    return DEV_MAC
