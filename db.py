"""DB connection config.

Reads `.env` from the project root if present, falls back to `os.environ`.
The password has no in-code default -- if it is not set anywhere, this module
raises a clear KeyError at import time rather than connecting with a placeholder.
"""
import os
from pathlib import Path


def _load_env_file(path: Path) -> None:
    if not path.exists():
        return
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        key = key.strip()
        value = value.strip().strip('"').strip("'")
        # real env vars win over .env
        os.environ.setdefault(key, value)


_load_env_file(Path(__file__).parent / ".env")

DB_CONFIG = {
    "host": os.environ.get("RING_DB_HOST", "100.108.175.102"),
    "port": int(os.environ.get("RING_DB_PORT", "5432")),
    "dbname": os.environ.get("RING_DB_NAME", "my_app_db"),
    "user": os.environ.get("RING_DB_USER", "my_app_user"),
    "password": os.environ["RING_DB_PASSWORD"],
}
