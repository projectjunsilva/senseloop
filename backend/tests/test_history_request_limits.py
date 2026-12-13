import io
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

from history_client import HistoryClient


class HistoryRequestLimitsTest(unittest.TestCase):
    def test_all_sensors_modes_and_cursor_pages_share_request_spacing(self):
        now = 0.0
        sent = []

        def advance(seconds):
            nonlocal now
            now += seconds

        def respond(request, timeout):
            sent.append((now, parse_qs(urlsplit(request.full_url).query)))
            return io.BytesIO(b'{"rows": []}')

        client = HistoryClient("https://research.example", "fixture-key")
        window = {"start": "2026-12-01T00:00:00+09:00", "end": "2026-12-08T00:00:00+09:00"}
        with patch("history_client.monotonic", side_effect=lambda: now), \
                patch("history_client.sleep", side_effect=advance), \
                patch("history_client.urlopen", side_effect=respond):
            for mode in ("direct", "mobile"):
                for sensor in ("sensor 01", "sensor 02"):
                    client.fetch_page(sensor=sensor, mode=mode, **window)
                    client.fetch_page(sensor=sensor, mode=mode, cursor="next-page", **window)

            with self.assertRaises(ValueError):
                client.fetch_page(sensor="sensor 01", mode="direct", limit=5001, **window)
            with self.assertRaises(ValueError):
                client.fetch_page(sensor="sensor 01", mode="direct",
                                  start=window["start"], end="2026-12-08T00:00:01+09:00")

        self.assertEqual([0, 10, 20, 30, 40, 50, 60, 70], [stamp for stamp, _ in sent])
        for first, second in zip(sent[::2], sent[1::2]):
            _, original = first
            _, next_page = second
            self.assertNotIn("cursor", original)
            self.assertEqual(["5000"], original["limit"])
            self.assertEqual({**original, "cursor": ["next-page"]}, next_page)
