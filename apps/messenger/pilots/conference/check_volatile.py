# SPDX-License-Identifier: GPL-3.0-or-later
"""Check a fresh, disposable Synapse fixture without reading participant or message data."""
from contextlib import closing
from pathlib import Path
import sqlite3
import sys

from vellivex_conference import CONFERENCE_ROOM_EVENTS


def check_fixture(database: Path):
    uri = database.resolve().as_uri() + "?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.execute("BEGIN")
        # Guard against a false pass caused by checking an unused homeserver.
        if not db.execute("SELECT 1 FROM current_state_events WHERE type='m.room.encryption' LIMIT 1").fetchone():
            raise AssertionError("Expected a populated encrypted-room fixture")
        types = tuple(sorted(CONFERENCE_ROOM_EVENTS))
        slots = ",".join("?" for _ in types)
        for table, column in (
            ("events", "type"), ("current_state_events", "type"), ("state_events", "type"),
            ("state_groups_state", "type"), ("current_state_delta_stream", "type"),
            ("event_json", "json_extract(json, '$.type')"), ("delayed_events", "event_type"),
        ):
            query = f"SELECT 1 FROM {table} WHERE {column} IN ({slots}) LIMIT 1"
            if db.execute(query, types).fetchone():
                raise AssertionError("The fixture retained a conference record in " + table)
        # This dedicated test creates no unrelated sticky events.
        if db.execute("SELECT 1 FROM sticky_events LIMIT 1").fetchone():
            raise AssertionError("The fixture retained a sticky event")


if __name__ == "__main__":
    try:
        check_fixture(Path(sys.argv[1]))
    except (AssertionError, sqlite3.Error, OSError, IndexError):
        raise SystemExit("Conference storage check failed") from None
