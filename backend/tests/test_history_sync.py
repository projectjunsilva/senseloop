import json
import sqlite3
import unittest
from contextlib import closing
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch

from history_sync import sync_next_page


class HistorySyncTest(unittest.TestCase):
    def test_resumes_from_saved_cursor_after_timeout(self):
        calls = []
        window = "sensor 01|direct|2026-12-01T00:00Z|2026-12-02T00:00Z"

        def fetch_page(cursor):
            calls.append(cursor)
            if cursor is None:
                return {"rows": [{"temp": 20}], "next_cursor": "page-2"}
            self.assertEqual("page-2", cursor)
            if len(calls) == 2:
                raise TimeoutError("가짜 네트워크 오류")
            return {"rows": [{"temp": 21}], "next_cursor": None}

        with TemporaryDirectory() as directory:
            db_path = Path(directory) / "history.sqlite3"

            self.assertEqual("page-2", sync_next_page(db_path, window, fetch_page))
            with self.assertRaises(TimeoutError):
                sync_next_page(db_path, window, fetch_page)

            self.assertIsNone(sync_next_page(db_path, window, fetch_page))
            self.assertIsNone(sync_next_page(db_path, window, fetch_page))
            self.assertEqual([None, "page-2", "page-2"], calls)

            with closing(sqlite3.connect(db_path)) as db:
                pages = db.execute("""
                    SELECT rows_json, next_cursor
                    FROM history_sync_pages
                    ORDER BY page_number
                """).fetchall()

            self.assertEqual(
                [([{"temp": 20}], "page-2"), ([{"temp": 21}], None)],
                [(json.loads(rows), cursor) for rows, cursor in pages],
            )

    def test_commit_lock_retries_the_page_and_assessments_without_another_request(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "history.sqlite3"
            with closing(sqlite3.connect(path)) as reader:
                self.assertEqual("delete", reader.execute("PRAGMA journal_mode=DELETE").fetchone()[0])
                reader.execute("CREATE TABLE assessed (page INTEGER PRIMARY KEY)")

                def respond(_cursor):
                    reader.execute("BEGIN")
                    reader.execute("SELECT * FROM history_sync_pages").fetchall()
                    return {"rows": [{"temp": 20}], "next_cursor": "page-2"}

                def release(_delay):
                    # The failed COMMIT left neither cursor nor assessments behind.
                    self.assertEqual([], reader.execute("SELECT * FROM history_sync_pages").fetchall())
                    self.assertEqual([], reader.execute("SELECT * FROM assessed").fetchall())
                    reader.rollback()

                def store(db, page_number, _rows):
                    db.execute("INSERT INTO assessed VALUES (?)", (page_number,))

                fetch = Mock(side_effect=respond)
                with (patch("history_sync.connect_history_database",
                            side_effect=lambda db: sqlite3.connect(db, timeout=0)),
                      patch("history_sync.sleep", side_effect=release) as retry):
                    self.assertEqual("page-2", sync_next_page(path, "window", fetch, store_assessments=store))
                fetch.assert_called_once_with(None)
                retry.assert_called_once()
                self.assertEqual([(1, "page-2")], reader.execute(
                    "SELECT page_number, next_cursor FROM history_sync_pages").fetchall())
                self.assertEqual([(1,)], reader.execute("SELECT page FROM assessed").fetchall())

    def test_persistent_commit_lock_keeps_the_last_committed_cursor(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "history.sqlite3"
            with closing(sqlite3.connect(path)) as reader:
                reader.execute("PRAGMA journal_mode=DELETE")
                sync_next_page(path, "window", lambda _: {"rows": [], "next_cursor": "page-2"})

                def respond(_cursor):
                    reader.execute("BEGIN")
                    reader.execute("SELECT * FROM history_sync_pages").fetchall()
                    return {"rows": [{"temp": 20}], "next_cursor": "page-3"}

                fetch = Mock(side_effect=respond)
                with (patch("history_sync.connect_history_database",
                            side_effect=lambda db: sqlite3.connect(db, timeout=0)),
                      patch("history_sync.sleep") as retry,
                      self.assertRaises(sqlite3.OperationalError) as error):
                    sync_next_page(path, "window", fetch)
                self.assertEqual(sqlite3.SQLITE_BUSY, error.exception.sqlite_errorcode)
                self.assertEqual((1, 2, 4), tuple(call.args[0] for call in retry.call_args_list))
                fetch.assert_called_once_with("page-2")
                self.assertEqual([(1, "page-2")], reader.execute(
                    "SELECT page_number, next_cursor FROM history_sync_pages").fetchall())


class HistoryClientTest(unittest.TestCase):
    def test_seven_days_of_ten_second_samples_use_thirteen_pages_once(self):
        from io import BytesIO
        from unittest.mock import patch
        from urllib.parse import parse_qs, urlsplit
        from history_client import HistoryClient

        total = 7 * 24 * 60 * 6
        queries = []

        def respond(request, timeout):
            query = parse_qs(urlsplit(request.full_url).query)
            offset = int(query.get("cursor", ["0"])[0])
            self.assertEqual(len(queries) * 5000, offset)
            self.assertEqual(["5000"], query["limit"])
            if queries:
                self.assertEqual({**queries[0], "cursor": [str(offset)]}, query)
            queries.append(query)
            stop = min(total, offset + 5000)
            page = {"rows": [{"index": i} for i in range(offset, stop)]}
            if stop < total:
                page["next_cursor"] = str(stop)
            return BytesIO(json.dumps(page).encode())

        client = HistoryClient("https://research.example", "test-key")

        def fetch(cursor):
            return client.fetch_page(sensor="sensor 01", mode="direct", cursor=cursor,
                                     start="2026-12-01T00:00:00+09:00", end="2026-12-08T00:00:00+09:00")

        with TemporaryDirectory() as folder, patch("history_client.sleep"), \
                patch("history_client.urlopen", side_effect=respond):
            db_path = Path(folder) / "week.sqlite3"
            while sync_next_page(db_path, "week", fetch) is not None:
                pass
            self.assertIsNone(sync_next_page(db_path, "week", fetch))
            self.assertEqual(13, len(queries))
            with closing(sqlite3.connect(db_path)) as db:
                pages = db.execute("SELECT rows_json FROM history_sync_pages ORDER BY page_number")
                self.assertEqual(list(range(total)), [r["index"] for p, in pages for r in json.loads(p)])

    def test_leaves_headroom_under_the_team_rate_limit(self):
        from io import BytesIO
        from unittest.mock import patch

        from history_client import HistoryClient

        elapsed = 0.0
        request_times = []

        def wait(seconds):
            nonlocal elapsed
            elapsed += seconds

        def record_request(*args, **kwargs):
            request_times.append(elapsed)
            return BytesIO(b'{"rows": [], "next_cursor": null}')

        client = HistoryClient("https://research.example", "test-key")
        with (
            patch("history_client.monotonic", side_effect=lambda: elapsed),
            patch("history_client.sleep", side_effect=wait),
            patch("history_client.urlopen", side_effect=record_request),
        ):
            for sensor_number in range(1, 35):
                client.fetch_page(
                    sensor=f"sensor {sensor_number:02d}",
                    start="2026-12-01T00:00:00+09:00",
                    end="2026-12-01T00:05:00+09:00",
                    mode="direct",
                )

        self.assertEqual([index * 10 for index in range(34)], request_times)
        self.assertEqual(6, sum(at < 60 for at in request_times))

    def test_uses_saved_cursor_for_the_next_http_request(self):
        from functools import partial
        from io import BytesIO
        from unittest.mock import patch
        from urllib.parse import parse_qs, urlsplit

        from history_client import HistoryClient

        client = HistoryClient("https://research.example", "test-key")
        fetch_page = partial(
            lambda cursor, **query: client.fetch_page(cursor=cursor, **query),
            sensor="sensor 01",
            start="2026-12-01T00:00:00+09:00",
            end="2026-12-02T00:00:00+09:00",
            mode="direct",
        )

        with TemporaryDirectory() as directory:
            db_path = Path(directory) / "history.sqlite3"
            with (
                patch("history_client.urlopen") as open_url,
                patch("history_client.sleep"),
            ):
                open_url.side_effect = [
                    BytesIO(b'{"rows": [{"temp": 20}], "next_cursor": "page-2"}'),
                    BytesIO(b'{"rows": [{"temp": 21}]}'),
                ]
                self.assertEqual("page-2", sync_next_page(db_path, "test-window", fetch_page))
                self.assertIsNone(sync_next_page(db_path, "test-window", fetch_page))

            first, second = [call.args[0] for call in open_url.call_args_list]
            first_query = parse_qs(urlsplit(first.full_url).query)
            second_query = parse_qs(urlsplit(second.full_url).query)

            self.assertEqual("/sensor/api/history", urlsplit(first.full_url).path)
            self.assertEqual(["sensor 01"], first_query["sensor"])
            self.assertEqual(["5000"], first_query["limit"])
            self.assertEqual({**first_query, "cursor": ["page-2"]}, second_query)
            self.assertNotIn("cursor", first_query)
            self.assertEqual(["page-2"], second_query["cursor"])
            self.assertEqual("test-key", second.get_header("X-api-key"))
