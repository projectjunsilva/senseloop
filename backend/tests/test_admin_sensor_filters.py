"""Exercise admin filters against real persisted analysis, not separate game scores."""
import json
import re
import sqlite3
import unittest
from contextlib import closing
from datetime import datetime, timedelta, timezone
from html import unescape
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit

from admin_campus_map import EAST, NORTH, SCRIPT_HASH, SOUTH, WEST, position
from admin_sensor_view import SensorListRow, create_admin_router, sort_rows
from direct_history_pipeline import collect_direct_window
from field_ble_quality_store import refresh_field_ble_checkpoints
from research_map import MapClient, MapFetchError, sync_map
from test_ble_measurement_time import binding, event
from sensor_read_model import DirectSnapshot
from test_sensor_read_model import HistorySource

NOW = datetime(2026, 12, 10, 12, tzinfo=timezone.utc)


def sensor(number):
    return f"sensor {number:02d}"


class AdminSensorFiltersTest(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = Path(folder.name) / "sensors.sqlite3"
        self.endpoint = create_admin_router(lambda: self.path).routes[0].endpoint
        # Stale and delayed Direct evidence, including a newer failed sync.
        self.collect(1, [90])
        self.collect(2, [11], end=NOW - timedelta(minutes=5))
        self.collect(2, TimeoutError())
        self.collect(3, [6], end=NOW - timedelta(minutes=5))
        self.collect(3, [])
        self.collect(4, [])
        # 05 has never been checked. 06 has actual persistent measurement errors.
        self.collect(6, [3, 2, 1], temp=-5000)
        # Exercise the real field read model. Only finalized completion clears gap.
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("""CREATE TABLE attempts(session_id PRIMARY KEY, sensor_id,
                         user_id, status, snapshot, started_at, reason)""")
            for number, elapsed, status in (
                (7, timedelta(hours=48), "COMPLETED"),
                (8, timedelta(hours=48) - timedelta(milliseconds=1), "COMPLETED"),
                (9, timedelta(0), "COMPLETED"),
                (10, timedelta(hours=72), "COMPLETED"),
                (11, timedelta(hours=1), "COMPLETION_PENDING"),
                (12, timedelta(hours=48), "COMPLETED"),
            ):
                stamp = (NOW - elapsed).isoformat(timespec="microseconds")
                db.execute("INSERT INTO attempts VALUES(?,?,?,?,?,?,?)",
                           (f"s{number}", sensor(number), "user", status,
                            json.dumps({"completion": {"completedAt": stamp}}), stamp, None))
        self.before = self.path.read_bytes()

    def collect(self, number, ages, *, end=NOW, temp=21):
        rows = ages if isinstance(ages, Exception) else [
            {"sensor": sensor(number), "mode": "direct",
             "timestamp": (NOW - timedelta(minutes=age)).timestamp(),
             "temp": temp, "co2": 500} for age in ages
        ]
        collect_direct_window(self.path, HistorySource(rows), sensor=sensor(number),
                              start=end - timedelta(hours=2), end=end, clock=lambda: end)

    def page(self, **kwargs):
        with patch("admin_sensor_view.datetime", wraps=datetime) as clock, \
                patch.dict("os.environ", {"SENSELOOP_DIRECT_MAX_LAG_SECONDS": "600"}):
            clock.now.return_value = NOW
            response = self.endpoint(_=None, **kwargs)
        self.assertEqual(200, response.status_code)
        self.assertEqual("no-store", response.headers["cache-control"])
        self.assertIn(f"script-src 'sha256-{SCRIPT_HASH}'", response.headers["content-security-policy"])
        self.assertEqual(self.before, self.path.read_bytes())
        return response.body.decode()

    @staticmethod
    def rows(page):
        # Limit to actual list rows rather than dropdown labels or detail tables.
        table = page.split('aria-label="센서 상태 목록"', 1)[1]
        return dict((name, row) for row, name in re.findall(
            r'(<tr><th scope="row"><a href="[^"]+">(sensor \d+)</a>.*?</tr>)', table
        ))

    def ids(self, **kwargs):
        return list(self.rows(self.page(**kwargs)))

    def test_default_and_combined_filters(self):
        self.assertEqual([sensor(n) for n in range(1, 35)], self.ids())
        self.assertEqual([sensor(1)], self.ids(state="CAUTION", need="HIGH",
                                              reason="DIRECT_STALE"))
        self.assertEqual([sensor(2)], self.ids(state="CAUTION", need="MEDIUM",
                                              reason="DIRECT_DELAYED", direct_sync="UNAVAILABLE"))
        self.assertEqual([], self.ids(state="PENDING", need="HIGH"))
        page = self.page(state="PENDING", need="HIGH")
        self.assertIn("센서 0대 / 전체 34대", page)
        self.assertIn("조건에 맞는 센서가 없습니다.", page)

    def test_campus_map_renders_cached_coordinates_with_list_states_and_filters(self):
        def location(number, latitude, longitude, mode="direct"):
            return {
                "sensor": sensor(number), "mode": mode, "latitude": latitude, "longitude": longitude,
            }

        client = Mock(spec=MapClient)
        client.fetch.return_value = [
            location(2, 36.628, 127.457),
            location(5, 36.627, 127.459, "mobile"),
            location(6, 36.629, 127.460),
            location(3, 36.627, 127.456),
            location(3, 36.630, 127.462, "mobile"),
            location(4, 36.680, 127.457),
            location(7, 0, 0),
        ]
        sync_map(self.path, client, clock=lambda: NOW)
        client.fetch.side_effect = MapFetchError("MAP_CONNECTION_FAILED")
        sync_map(self.path, client, clock=lambda: NOW + timedelta(minutes=1))
        self.before = self.path.read_bytes()

        page = self.page(sensor=sensor(2), panel="quality")
        self.assertLess(page.index('class="filters"'), page.index('id="campus-map-title"'))
        self.assertLess(page.index('id="campus-map-title"'), page.index('aria-label="센서 상태 목록"'))
        self.assertIn("지도에 3대 / 조회 결과 34대 · 좌표 미확인 30대 · 지도 범위 밖 1대", page)
        self.assertIn('sensor 03</a><span>좌표 충돌</span>', page)
        self.assertIn('sensor 04</a><span>지도 범위 밖</span>', page)
        self.assertIn('sensor 07</a><span>좌표 오류</span>', page)
        self.assertIn('sensor 08</a><span>좌표 없음</span>', page)
        self.assertIn('data-reason="Direct 지연 · 5분 이상"', page)
        self.assertIn("© OpenStreetMap contributors", page)
        pins = re.findall(r'<a class="campus-pin ([^"]+)" href="([^"]+)"[^>]+>(\d+)</a>', page)
        self.assertEqual(["02", "05", "06"], [number for _, _, number in pins])
        for state, href, number in pins:
            self.assertIn(f'class="state {state}"', self.rows(page)[f"sensor {number}"])
            link = urlsplit(unescape(href))
            query = parse_qs(link.query)
            self.assertEqual([f"sensor {number}"], query["sensor"])
            self.assertEqual(["overview"], query["panel"])
            self.assertEqual("sensor-detail-title", link.fragment)
        self.assertRegex(page, r'<a class="campus-pin caution"[^>]+aria-current="true">02</a>')

        filtered = self.page(state="CAUTION", need="MEDIUM", direct_sync="UNAVAILABLE", sort="need")
        self.assertEqual([sensor(2)], list(self.rows(filtered)))
        self.assertRegex(filtered, r'<a class="campus-pin caution"[^>]+need=MEDIUM[^>]+state=CAUTION'
                                   r'[^>]+direct_sync=UNAVAILABLE[^>]+sort=need[^>]+>02</a>')
        self.assertNotIn('class="campus-pin pending"', filtered)
        self.assertNotIn('class="campus-pin inspection_candidate"', filtered)
        self.assertNotIn('class="campus-missing"', filtered)
        legend = filtered.split('class="campus-map-legend"', 1)[1].split('</ul>', 1)[0]
        links = {state: urlsplit(unescape(href)) for state, href in
                 re.findall(r'<li class="([^"]+)"><a href="([^"]+)"', legend)}
        self.assertEqual("campus-map", links["caution"].fragment)
        self.assertEqual(["ALL"], parse_qs(links["caution"].query)["state"])
        replaced = parse_qs(links["pending"].query)
        self.assertEqual(["PENDING"], replaced["state"])
        self.assertEqual(["MEDIUM"], replaced["need"])
        self.assertEqual(["UNAVAILABLE"], replaced["direct_sync"])
        self.assertEqual(["need"], replaced["sort"])

    def test_campus_map_with_no_coordinates_still_has_the_local_basemap(self):
        page = self.page()
        self.assertIn("현재 조회 결과에 지도에 표시할 수 있는 센서가 없습니다.", page)
        self.assertIn('<svg class="campus-basemap"', page)
        self.assertIn('data-map-action="reset"', page)
        self.assertEqual(1, page.count("<script>"))
        self.assertNotIn("tile.openstreetmap.org", page)
        self.assertEqual((0, 0), position(NORTH, WEST))
        x, y = position(SOUTH, EAST)
        self.assertAlmostEqual(100, x)
        self.assertAlmostEqual(100, y)
        self.assertIsNone(position(NORTH + 0.001, WEST))

    def test_admin_displays_confirmed_long_absence_and_map_only_warning(self):
        collect_direct_window(
            self.path, HistorySource([]), sensor=sensor(7), start=NOW - timedelta(hours=36),
            end=NOW, clock=lambda: NOW,
        )
        client = Mock(spec=MapClient)
        client.fetch.return_value = [{
            "sensor": sensor(8), "mode": "direct", "temperature": 18, "co2": 540,
            "time": (NOW - timedelta(days=24)).isoformat(), "fresh": False,
        }]
        sync_map(self.path, client, clock=lambda: NOW)
        self.before = self.path.read_bytes()
        page = self.page()
        rows = self.rows(page)
        self.assertIn("Direct 36시간 이상 미수신 확인", rows[sensor(7)])
        self.assertIn("점검 후보", rows[sensor(7)])
        self.assertIn("확인 필요 · Map 장기 미갱신, History 확인 대기", rows[sensor(8)])
        self.assertIn("판정 보류", rows[sensor(8)])
        self.assertEqual([sensor(7)], self.ids(reason="DIRECT_LONG_ABSENCE"))

    def test_map_snapshot_shows_live_direct_without_overwriting_history(self):
        def sample(number, mode, temperature, age):
            return {
                "sensor": sensor(number), "mode": mode, "temperature": temperature, "co2": 575,
                "time": (NOW - timedelta(minutes=age)).isoformat(), "fresh": True,
            }

        client = Mock(spec=MapClient)
        client.fetch.return_value = [sample(1, "direct", 21, 1), sample(4, "direct", 19, 12)]
        sync_map(self.path, client, clock=lambda: NOW - timedelta(minutes=2))
        client.fetch.return_value = [sample(1, "direct", 22, 1), sample(2, "mobile", 99, 1),
                                     sample(5, "direct", 17, 8)]
        sync_map(self.path, client, clock=lambda: NOW)
        self.before = self.path.read_bytes()
        page = self.page(sensor=sensor(1))
        rows = self.rows(page)
        self.assertIn("마지막 조회 성공 2026-12-10 21:00:00 KST", page)
        self.assertIn("22 °C · 575 ppm", rows[sensor(1)])
        self.assertIn("Map · 2026-12-10 20:59:00", rows[sensor(1)])
        self.assertIn("History · 2026-12-10 19:30:00", rows[sensor(1)])
        self.assertNotIn("99 °C", rows[sensor(2)])
        self.assertIn("Map 응답에 Direct 측정 없음", rows[sensor(2)])
        self.assertIn("보존된 값", rows[sensor(4)])
        self.assertIn("2026-12-10 20:52:00 · 이전 측정", rows[sensor(5)])
        self.assertIn("<dt>연구실 최신 Direct (Map)</dt><dd>22 °C · 575 ppm</dd>", page)
        self.assertEqual([sensor(1)], self.ids(reason="DIRECT_STALE", need="HIGH"))
        self.assertEqual(2, client.fetch.call_count)

    def test_state_counts_use_filtered_list_even_with_other_sensor_selected(self):
        cases = (
            ({}, [1, 3, 30, 0]),
            (dict(need="HIGH", sensor=sensor(5)), [1, 1, 0, 0]),
            (dict(state="PENDING", need="HIGH"), [0, 0, 0, 0]),
        )
        for query, expected in cases:
            with self.subTest(query=query):
                page = self.page(**query)
                counts = re.findall(r'<li class="count [^"]+">([^<]+) <strong>([0-9]+)대</strong>', page)
                self.assertEqual(["점검 후보", "주의", "판정 보류", "정상"], [name for name, _ in counts])
                self.assertEqual(expected, [int(n) for _, n in counts])
                self.assertEqual(sum(expected), len(self.rows(page)))

    def test_overview_separates_reasons_from_missing_inputs_and_previous_reading(self):
        page = self.page(sensor=sensor(2)).split('id="sensor-list"', 1)[0]
        findings, missing = page.split("<h4>정보 부족</h4>")
        self.assertIn("<li>Direct 지연 · 5분 이상</li>", findings)
        self.assertIn("<li>최신 Direct 자료</li>", missing)
        self.assertIn("연구실 연결 실패 · 이전 측정값 표시", missing)
        self.assertIn("2026-12-10 20:49:00", missing)
        empty = self.page(sensor=sensor(5)).split('id="sensor-list"', 1)[0]
        self.assertNotIn("이전 측정값 표시", empty)
        self.assertNotIn("<li>확인된 활성 사유 없음</li>", empty)
        quality = self.rows(self.page())[sensor(6)]
        for reason in ("일시 측정 오류", "지속 측정 오류"):
            self.assertIn(f"<li>Direct · 온도 · {reason}</li>", quality)

    def test_only_measurement_errors_use_warning_style(self):
        valid = self.page(sensor=sensor(1), panel="measurements")
        invalid = self.page(sensor=sensor(6), panel="measurements")
        self.assertIn('<p class="muted">저장된 입력·항목 오류 없음</p>', valid)
        self.assertIn('<p class="history-warnings">허용 범위 밖', invalid)

    def test_board_preserves_number_order_query_and_selection(self):
        page = self.page(sort="need", sensor=sensor(2))
        board = page.split('<nav class="board"', 1)[1].split("</nav>", 1)[0]
        links = re.findall(r'<a class="tile [^"]+" href="([^"]+)"([^>]*)>([0-9]+)</a>', board)
        self.assertEqual(list(range(1, 35)), [int(n) for _, _, n in links])
        self.assertEqual([sensor(1), sensor(6)], list(self.rows(page))[:2])
        for href, attrs, number in links:
            params = parse_qs(urlsplit(unescape(href)).query)
            self.assertEqual(["need"], params["sort"])
            self.assertEqual([f"sensor {number}"], params["sensor"])
            self.assertEqual(number == "02", 'aria-current="true"' in attrs)
        self.assertIn('aria-label="sensor 02 · 주의 · 재확인 중간"', board)

    def test_board_respects_filters_and_high_shortcut_uses_whole_campus(self):
        page = self.page(state="CAUTION")
        self.assertIn('재확인 높음 <strong>2대</strong>', page)
        self.assertEqual(3, page.count('class="tile caution"'))
        self.assertNotIn('class="tile inspection_candidate"', page)
        self.assertNotIn('<nav class="board"', self.page(state="PENDING", need="HIGH"))
        self.assertIn('class="tile pending"', self.page())
        self.assertIn('class="tile inspection_candidate"', self.page(need="HIGH"))

    def test_pager_uses_filtered_sort_and_keeps_period_without_old_cursor(self):
        page = self.page(sensor=sensor(6), need="HIGH", sort="direct_newest",
                         panel="reasons", rh_days="30")
        pager = page.split('<nav class="pager"', 1)[1].split("</nav>", 1)[0]
        self.assertIn("1 / 2", pager)
        self.assertIn('aria-disabled="true">← 이전', pager)
        url = unescape(re.search(r'href="([^"]+)"', pager)[1])
        params = parse_qs(urlsplit(url).query)
        self.assertEqual(["sensor 01"], params["sensor"])
        self.assertEqual(["reasons"], params["panel"])
        self.assertEqual(["30"], params["rh_days"])
        self.assertEqual(["HIGH"], params["need"])
        self.assertNotIn("rh_before_id", params)

    def test_removing_one_filter_keeps_other_filters_and_selected_panel(self):
        page = self.page(sensor=sensor(2), panel="quality", state="CAUTION", need="HIGH")
        self.assertIn("선택한 센서는 현재 필터 결과에 없습니다", page)
        link = re.search(r'href="([^"]+)" aria-label="재확인 · 높음 해제"', page)[1]
        params = parse_qs(urlsplit(unescape(link)).query)
        self.assertEqual(["ALL"], params["need"])
        self.assertEqual(["CAUTION"], params["state"])
        self.assertEqual(["sensor 02"], params["sensor"])
        self.assertEqual(["quality"], params["panel"])

    def test_quality_reason_matches_real_persisted_code(self):
        self.assertEqual([sensor(6)], self.ids(reason="PERSISTENT_MEASUREMENT_ERROR",
                                              state="INSPECTION_CANDIDATE", need="HIGH"))
        row = self.rows(self.page())[sensor(6)]
        self.assertIn("Direct · 온도 · 지속 측정 오류", row)

    def test_collecting_empty_and_failed_are_distinct(self):
        self.assertEqual([sensor(1), sensor(6)], self.ids(direct_sync="VALID"))
        self.assertEqual([sensor(3), sensor(4)], self.ids(direct_sync="EMPTY"))
        self.assertEqual([sensor(2)], self.ids(direct_sync="UNAVAILABLE"))
        self.assertIn(sensor(5), self.ids(direct_sync="NOT_CHECKED"))
        self.assertNotIn(sensor(4), self.ids(direct_sync="NOT_CHECKED"))
        rows = self.rows(self.page())
        self.assertIn("Direct 지연", rows[sensor(2)])
        self.assertIn("연구실 연결 실패", rows[sensor(2)])
        self.assertIn("조회 완료 · 해당 구간 유효 이력 없음", rows[sensor(3)])
        self.assertIn("20:54:00", rows[sensor(3)])  # Previous valid measurement retained.
        self.assertIn("미산출", rows[sensor(4)])

    def test_gap_boundary_and_no_history_do_not_change_analysis(self):
        self.assertEqual([sensor(7), sensor(10), sensor(12)], self.ids(gap="AT_LEAST_48H"))
        self.assertEqual([sensor(8), sensor(9)], self.ids(gap="UNDER_48H"))
        self.assertIn(sensor(11), self.ids(gap="NO_HISTORY"))
        rows = self.rows(self.page(gap="AT_LEAST_48H"))
        for row in rows.values():
            self.assertIn('class="state pending"', row)
            self.assertIn("<td>미산출</td>", row)
        self.assertIn("48시간 0분 0초 경과", rows[sensor(7)])
        self.assertIn("0시간 0분 0초 경과", self.rows(self.page())[sensor(9)])
        self.assertIn("현장 공백: 완료 이력 없음", self.rows(self.page())[sensor(11)])

    def test_sorts_unknown_last_and_numeric_ties(self):
        self.assertEqual([sensor(n) for n in (1, 6, 2, 3)], self.ids(sort="need")[:4])
        self.assertEqual([sensor(n) for n in (1, 2, 3, 6)], self.ids(sort="direct_oldest")[:4])
        self.assertEqual([sensor(n) for n in (6, 3, 2, 1)], self.ids(sort="direct_newest")[:4])
        self.assertEqual([sensor(n) for n in (10, 7, 12, 8, 9)], self.ids(sort="gap_longest")[:5])

    def test_ble_reason_filter_and_checkpoint_failure_are_independent_of_direct(self):
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("""CREATE TABLE observations(session_id, event_id, payload,
                         qualification, reason, PRIMARY KEY(session_id,event_id))""")
            db.execute("INSERT INTO attempts VALUES(?,?,?,?,?,?,?)",
                       ("ble", sensor(1), "user", "ACTIVE",
                        json.dumps({"sensorBinding": binding()}), NOW.isoformat(), None))
            payload = event("stale", NOW, NOW - timedelta(hours=1))
            db.execute("INSERT INTO observations VALUES(?,?,?,?,?)",
                       ("ble", "stale", json.dumps(payload), "ACTIVE_QUALIFIED", None))
        refresh_field_ble_checkpoints(self.path, as_of=NOW)
        self.before = self.path.read_bytes()
        self.assertEqual([sensor(1)], self.ids(reason="BLE_DATA_STALE", gap="NO_HISTORY"))
        with closing(sqlite3.connect(self.path)) as db, db:
            db.execute("UPDATE field_ble_meta SET version='future-unsupported'")
        self.before = self.path.read_bytes()
        self.assertEqual([], self.ids(reason="BLE_DATA_STALE"))
        page = self.page(reason="DIRECT_STALE")
        self.assertEqual([sensor(1)], list(self.rows(page)))
        self.assertIn("현장 BLE 판정 보류", self.rows(page)[sensor(1)])
        detail = self.page(sensor=sensor(1)).split('id="sensor-list"', 1)[0]
        active, missing = detail.split("<h4>활성 사유</h4>")[1].split("<h4>정보 부족</h4>")
        self.assertIn("Direct 장시간 미갱신", active)
        self.assertNotIn("현장 BLE 판정 보류", active)
        self.assertIn("현장 BLE 판정 보류", missing)

    def test_low_is_not_unknown_in_order(self):
        # NORMAL currently requires all input contracts, including known-problem
        # settings. Test ordering directly without pretending those inputs exist.
        rows = [
            SensorListRow(sensor(n), state, need, frozenset(), DirectSnapshot(sensor(n)), None, "")
            for n, state, need in ((3, "PENDING", None), (12, "NORMAL", "LOW"),
                                   (10, "NORMAL", "LOW"), (4, "CAUTION", "HIGH"))
        ]
        self.assertEqual([sensor(n) for n in (4, 10, 12, 3)],
                         [row.sensor for row in sort_rows(rows, "need")])

    def test_selection_links_keep_filters_and_detail_can_be_closed(self):
        query = dict(state="CAUTION", need="MEDIUM", reason="DIRECT_DELAYED",
                     direct_sync="UNAVAILABLE", gap="NO_HISTORY", sort="need")
        page = self.page(**query)
        self.assertEqual([sensor(2)], list(self.rows(page)))
        link = re.search(r'<a href="([^"]+)">sensor 02</a>', page)[1]
        params = parse_qs(urlsplit(unescape(link)).query)
        self.assertEqual({key: [value] for key, value in query.items()} | {"sensor": [sensor(2)]}, params)
        detail = self.page(sensor=sensor(1), **query)
        self.assertIn('id="sensor-detail-title">sensor 01', detail)
        self.assertEqual([sensor(2)], list(self.rows(detail)))
        self.assertIn('name="sensor" value="sensor 01"', detail)
        self.assertIn('<option value="UNAVAILABLE" selected>', detail)
        close = re.search(r'<a href="([^"]+)" class="close-detail">상세 닫기</a>', detail)[1]
        self.assertEqual({key: [value] for key, value in query.items()},
                         parse_qs(urlsplit(unescape(close)).query))

    def test_detail_tabs_keep_filter_and_render_only_requested_panel(self):
        query = dict(state="CAUTION", sort="need")
        overview = self.page(sensor=sensor(1), **query)
        self.assertIn('aria-current="page">개요', overview)
        targets = (("measurements", "측정값", "최근 24시간 측정 이력"),
                   ("quality", "품질 판정", "측정 품질 판정 및 이력"),
                   ("reasons", "판정 이력", "이상 사유별 판정 이력"),
                   ("field", "현장 검증", "현장 관측과 미션 완료"))
        for panel, label, heading in targets:
            with self.subTest(panel=panel):
                href = re.search(r'<a href="([^"]+)">' + label + '</a>', overview)[1]
                params = {k: v[0] for k, v in parse_qs(urlsplit(unescape(href)).query).items()}
                self.assertEqual(query | {"panel": panel, "sensor": sensor(1)},
                                 {k: params[k] for k in (*query, "panel", "sensor")})
                view = self.page(**params)
                self.assertEqual(1, view.count(' aria-current="page"'))
                self.assertIn(f'aria-current="page">{label}', view)
                self.assertIn(heading, view)
                self.assertIn(f'name="panel" value="{panel}"', view)
                self.assertEqual(list(self.rows(overview)), list(self.rows(view)))
                for other_panel, _, other_heading in targets:
                    if other_panel != panel:
                        self.assertNotIn(other_heading, view)


if __name__ == "__main__":
    unittest.main()
