import json
import sqlite3
from contextlib import closing
from time import sleep
from typing import Callable

from history_database import HistoryDatabase, connect_history_database, is_database_busy


PAGE_SAVE_RETRY_DELAYS = (1, 2, 4)


def last_saved_page(db, window_key):
    return db.execute(
        """SELECT page_number, next_cursor FROM history_sync_pages
           WHERE window_key = ? ORDER BY page_number DESC LIMIT 1""",
        (window_key,),
    ).fetchone()


def sync_next_page(
    db_path: HistoryDatabase,
    window_key: str,
    fetch_page: Callable[[str | None], dict],
    *,
    store_assessments: Callable[[sqlite3.Connection, int, list[dict]], None] | None = None,
) -> str | None:
    """한 페이지를 저장하고 다음 커서를 반환한다. None이면 수집 완료다."""
    with closing(connect_history_database(db_path)) as db:
        db.execute("""
            CREATE TABLE IF NOT EXISTS history_sync_pages (
                window_key TEXT NOT NULL,
                page_number INTEGER NOT NULL,
                rows_json TEXT NOT NULL,
                next_cursor TEXT,
                PRIMARY KEY (window_key, page_number)
            )
        """)

        last_page = last_saved_page(db, window_key)

    page_number, cursor = (0, None) if last_page is None else last_page
    if last_page is not None and cursor is None:
        return None

    # Close the read connection before waiting on Research.
    page = fetch_page(cursor)
    if not isinstance(page, dict):
        raise ValueError("history 응답은 객체여야 합니다.")

    rows = page.get("rows")
    if not isinstance(rows, list) or len(rows) > 5000 or any(not isinstance(row, dict) for row in rows):
        raise ValueError("history 응답의 rows는 객체 배열이어야 합니다.")

    next_cursor = page.get("next_cursor")
    if next_cursor is not None and (not isinstance(next_cursor, str) or not next_cursor.strip()):
        raise ValueError("next_cursor는 비어 있지 않은 문자열 또는 null이어야 합니다.")

    payload = json.dumps(rows, ensure_ascii=False, allow_nan=False)
    for attempt in range(len(PAGE_SAVE_RETRY_DELAYS) + 1):
        try:
            with closing(connect_history_database(db_path)) as db, db:
                db.execute("BEGIN IMMEDIATE")
                current = last_saved_page(db, window_key)
                if current != last_page:
                    if current is not None and current[0] > page_number:
                        return current[1]
                    raise RuntimeError("Saved history cursor changed while fetching a page.")
                if next_cursor is not None and db.execute(
                    """SELECT 1 FROM history_sync_pages WHERE window_key = ? AND next_cursor = ? LIMIT 1""",
                    (window_key, next_cursor),
                ).fetchone() is not None:
                    raise ValueError("이미 받은 커서가 반복되었습니다.")
                db.execute(
                    """INSERT INTO history_sync_pages (window_key, page_number, rows_json, next_cursor)
                       VALUES (?, ?, ?, ?)""",
                    (window_key, page_number + 1, payload, next_cursor),
                )
                if store_assessments is not None:
                    store_assessments(db, page_number + 1, rows)
            return next_cursor
        except sqlite3.OperationalError as exc:
            if not is_database_busy(exc) or attempt == len(PAGE_SAVE_RETRY_DELAYS):
                raise
            # The page, cursor and assessments were rolled back together. Reuse this response.
            sleep(PAGE_SAVE_RETRY_DELAYS[attempt])
