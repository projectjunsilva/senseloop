"""SenseLoop filming companion. Run from a separate checkout, never on OCI.
No deployment, site credentials, real network collectors, or existing database.
"""
from __future__ import annotations

import argparse
from collections import Counter
from contextlib import closing
from datetime import datetime, timedelta, timezone
from html import escape
import json
import os
from pathlib import Path
import re
import secrets
import sys
from tempfile import TemporaryDirectory
import threading
from types import SimpleNamespace
from unittest.mock import patch
from urllib.parse import urlencode
from uuid import uuid4


def require(condition, msg):
    if not condition:
        raise RuntimeError(msg)


def now():
    return datetime.now(timezone.utc)


def stamp(t):
    return t.isoformat(timespec="microseconds")


def sid(n):
    return f"sensor {n:02d}"


VISIBLE = set(range(1, 35)) - {11, 19, 24, 25, 27, 30, 34}
NORMAL = VISIBLE - {7, 15, 10, 32}
LATE = {10, 32}
RECOMMENDATIONS = (7, 32)
STARTING_UNITS = 20_000 * 100_000
GHOST = "legend-ghost"
EARTH = "legend-earth"
ABSENT = {GHOST, EARTH}
ADMIN_URL = "http://localhost:8765"


def coords(path, stage):
    if path:
        source = json.loads(path.read_text(encoding="utf-8-sig"))
        rows = source["sensors"] if isinstance(source, dict) else source
        valid = {row["sensorId"]: (row["latitude"], row["longitude"]) for row in rows
                 if row.get("status", "AVAILABLE") == "AVAILABLE"
                 and row.get("latitude") is not None and row.get("longitude") is not None}
        require(all(sid(n) in valid for n in VISIBLE), "Expected all 27 installation points.")
        points = {n: tuple(map(float, valid[sid(n)])) for n in VISIBLE}
    else:
        # Synthetic data for the tabletop rehearsal, NOT installation positions.
        points = {n: (round(36.63115 - (i // 5) * 0.00112, 6),
                      round(127.4537 + (i % 5) * 0.00132 + (i // 5) * 0.00021, 6))
                  for i, n in enumerate(sorted(VISIBLE))}
        points[7] = (36.628895, 127.457839)
        points[32] = (36.63075, 127.45614)
    if stage:
        require(path, "--stage-at-07 needs a coordinate file.")
        # One filming spot for both missions. BLE names and GPS eligibility stay distinct.
        points[32] = points[7]
        registry = main.DEFAULT_SENSOR_REGISTRATIONS
        registry[sid(32)] = registry[sid(32)].model_copy(update={"locationName": "시연용 가상 지점 (32)"})
    for n, point in points.items():
        require(admin_campus_map.position(*point) is not None, f"Check campus position of {sid(n)}.")
    return points


def mock_inputs(points, when, first=True):
    mapped = []
    for n in sorted(points):
        name, (lat, lon) = sid(n), points[n]
        # The two delayed sensors never get a fresh Direct point.
        t = ORIGIN - timedelta(hours=2 if n == 32 else 1, minutes=12) if n in LATE else when - timedelta(seconds=15)
        temp, gas = round(12 + (n % 7) * 0.7, 1), 445 + 9 * n
        mapped.append(dict(sensor=name, mode="direct", latitude=lat, longitude=lon,
                           time=t.isoformat(), temperature=temp, co2=gas, fresh=n not in LATE))
        if not first:
            continue
        for mode, fn in [("direct", collect_direct_window), ("mobile", collect_mobile_window)]:
            # Mobile comes from an earlier participant, before the missed scan on 32.
            measured = t if mode == "direct" else when - timedelta(hours=3)
            rows = [dict(sensor=name, mode=mode, temp=temp + j * 0.1, co2=gas + j,
                         timestamp=(measured + timedelta(seconds=10*j)).timestamp())
                    for j in (-2, -1, 0)]
            result = fn(main.database_path(), HistorySource(rows), sensor=name,
                        start=when-timedelta(hours=4), end=when, clock=lambda: when)
            require(result.complete, f"Incomplete fixture for {name} {mode}")
    sync_map(main.database_path(), SimpleNamespace(fetch=lambda: mapped), clock=lambda: when)


def api(response, expected=200):
    require(response.status_code == expected, f"HTTP {response.status_code} {response.text[:220]}")
    return response.json()


def play(f, n, points, *, ghost=False, level=1, list_id=None):
    # Normal API and evidence checks. Only the in-process rehearsal uses synthetic frames and clock.
    if list_id is None:
        session = f.start(sensor=sid(n))
    else:
        session = api(f.client.post("/api/v1/attempts", headers=f.player, json={
            "sensorId": sid(n), "requestId": str(uuid4()),
            "coreRuleVersion": main.CORE_VERSION, "listId": list_id,
        }), 201)
    if n in (7, 32):
        binding = session["sensorBinding"]
        require((binding["latitude"], binding["longitude"]) == points[n] and
                binding["bleName"] == {7: "opensrc1", 32: "opensrc4"}[n], "Wrong mission binding")
    uri = "/api/v1/attempts/" + session["sessionId"]
    lat, lon = points[n]
    gps = dict(f.gps_payload(), latitude=lat, longitude=lon)
    anchor = api(f.client.post(uri + "/gps", headers=f.player, json=gps))["activeAt"]
    start = f.clock
    ms = 75000 if level == 1 else 62500
    end = max(ms, 70000 if ghost else 0)
    payload = f.ghost_payload(anchor)
    payload.update(conditionMetOffsetMs=end, evidencePersistedOffsetMs=end, totalValidScanMs=end,
                   qualifiedNegativeScanMs=end, miningActiveMs=ms)
    payload["gpsIntervals"][-1]["endOffsetMs"] = end
    manifest = payload["observationManifest"]
    manifest["sealedAtOffsetMs"] = end
    if not ghost:
        events = []
        binding = session["sensorBinding"]
        for offset in (2000, 14000, 26000):
            event = f.target(anchor, offset, f"observation-{offset}")
            measured = (start + timedelta(milliseconds=offset-1000)).replace(microsecond=0)
            data = packet(int(measured.timestamp()), packet_type=binding["packetType"],
                          temperature=1700 + offset // 1000, gas=530 + offset // 1000)
            event.update(sensorId=sid(n), packetParsed=True, measuredAt=measured.isoformat(),
                         advertisement=dict(bleName=binding["bleName"], rawEncoding="BASE64", rawData=data))
            events.append(event)
        f.clock = start + timedelta(seconds=27)
        results = f.post_events(uri, *events)
        require(all(r["qualification"] == "ACTIVE_QUALIFIED" for r in results), str(results))
        ids = [e["eventId"] for e in events]
        payload.update(outcomeClaim="OBSERVED_COMPLETE", targetObserved=True,
                       activeQualifiedTargetObserved=True, observedEventIds=ids, qualifiedNegativeScanMs=2000)
        manifest.update(targetEventCount=len(ids), eventIds=ids)
    f.clock = start + timedelta(milliseconds=end + 1000)
    result = api(f.client.post(uri + "/submissions", headers=f.player, json=payload))
    require(result["status"] == "COMPLETED", f"Recording {n} failed: {result}")
    return result["reward"]


def seed_players():
    # Temp DB only. Registration retries won't fire the AFTER INSERT trigger twice.
    with closing(main.open_database()) as db, db:
        main.prepare_attempts(db)
        # Manual-only missions normally skip the draw. Stage just these two eggs
        # before the session is read back. Completion evidence still decides the element.
        db.execute("""CREATE TRIGGER filming_eggs AFTER INSERT ON attempts
            WHEN NEW.sensor_id IN ('sensor 32', 'sensor 07') BEGIN
            UPDATE attempts SET snapshot = json_set(NEW.snapshot,
                '$.grade', 'LEGEND', '$.drawResult.grade', 'LEGEND',
                '$.drawResult.drawMode', 'FILMING_FIXED',
                '$.drawResult.probabilities', json_object('normalPercent', 0, 'epicPercent', 0, 'legendPercent', 100))
            WHERE session_id = NEW.session_id;
        END""")
        db.execute("CREATE TABLE filming_catalog(species TEXT PRIMARY KEY, grade TEXT, element TEXT)")
        db.executemany("INSERT INTO filming_catalog VALUES (?,?,?)", [
            (s, grade, element) for grade in game_economy.PRODUCTION_RATE for element in game_economy.CATALOG
            if (s := grade.lower() + "-" + element.lower()) not in ABSENT])
        db.execute(f"""CREATE TRIGGER filming_start AFTER INSERT ON accounts BEGIN
            INSERT INTO game_wallet_transactions (user_id, kind, units, occurred_at, source_id)
                VALUES (NEW.user_id,'FILMING_FIXTURE',{STARTING_UNITS},NEW.created_at,'demo');
            INSERT INTO mission_monsters (session_id, instance_id, user_id, sensor_id, species_id,
                                          grade, element, acquired_at, cooldown_until)
                SELECT 'seed-'||NEW.user_id||species, lower(hex(randomblob(16))), NEW.user_id, 'sensor 01',
                       species, grade, element, NEW.created_at, NEW.created_at FROM filming_catalog;
        END""")


def analyze(t):
    result = run_analysis_cycle(main.database_path(), clock=lambda: t, publish=publish_analysis)
    require(not result.ble_error, str(result.ble_error))
    with closing(main.open_database()) as db:
        return read_analysis_snapshot(db, clock=lambda: t)["sensors"]


def verify(f, stage):
    rows = analyze(f.clock)
    states = {n: rows[sid(n)]["state"] for n in range(1, 35)}
    reasons = {n: {r["code"] for r in rows[sid(n)]["active_reasons"]} for n in (7, 32)}
    expected = {n: "NORMAL" if n in NORMAL else "CAUTION" if n in LATE else "PENDING"
                for n in range(1, 35)}
    if stage >= 1:
        expected[7] = "NORMAL"
    if stage == 2:
        expected[32] = "INSPECTION_CANDIDATE"
    diff = {sid(n): rows[sid(n)] for n in expected if expected[n] != states[n]}
    require(not diff, "Unexpected analysis: " + str(list(diff.items())[:1])[:2200])
    require("DIRECT_STALE" in reasons[32] and
            ("BLE_NO_OBSERVATION_REPEATED" if stage == 2 else "BLE_NO_OBSERVATION_SINGLE") in reasons[32],
            str(reasons))
    counts = Counter(states[n] for n in VISIBLE)
    print(f"STEP {stage} | 27 mapped {dict(counts)} | all 34 {dict(Counter(states.values()))}")
    print("  32", sorted(reasons[32]), "| 07", states[7])
    # Capture admin HTML through its login flow at the same instant as the test clock.
    with patch("admin_sensor_view.datetime", wraps=datetime) as wall:
        wall.now.return_value = f.clock
        page = f.client.get("/admin/")
    require(page.status_code == 200 and "지도에 27대 / 조회 결과 34대" in page.text, "Check admin map and authentication.")
    for code, count in counts.items():
        require(f'{admin_sensor_view.STATE_NAMES[code]} {count}대 필터 적용' in page.text,
                f"Incorrect map legend for {code}")


def check_account(f, missing):
    def me(path):
        return api(f.client.get("/api/v1/me/" + path, headers=f.player))
    game = me("game")
    slots = me("collection")["slots"]
    expected = {f"{grade.lower()}-{element.lower()}" for grade in game_economy.PRODUCTION_RATE
                for element in game_economy.CATALOG} - missing
    count = len(expected)
    revealed = {slot["speciesId"] for slot in slots if slot["discovered"]}
    require(len(slots) == 12 and revealed == expected, f"Unexpected discoveries: {revealed ^ expected}")
    found = sum(s["discovered"] for s in slots)
    require(found == count == game["ownedCount"], "Collection or storage mismatch")
    if count == 10:
        require(game["balanceUnits"] == STARTING_UNITS and game["pickaxeLevel"] == 1, str(game))
        eligible = api(f.client.get("/api/v1/missions?view=all", headers=f.player))["items"]
        require({m["sensorId"] for m in eligible if m["eligible"]} == {sid(n) for n in VISIBLE}, "Wrong missions")
    print(f"  Collection {found}/12 | pickaxe Lv.{game['pickaxeLevel']} | wallet {game['balanceUnits']/100000:,.3f}")


def filming_mission_lists(items, view):
    if view == "all":
        return default_mission_lists(items, view)
    locations = {item.sensorId: item for item in items if item.latitude is not None and item.longitude is not None}
    if view == "recommended":
        return [
            locations[sensor].model_copy(update={"participationMode": "RECOMMENDED"})
            for n in RECOMMENDATIONS if (sensor := sid(n)) in locations
            and locations[sensor].participationMode != "UNAVAILABLE"
        ]
    return [
        item.model_copy(update={"participationMode": "MANUAL_ONLY", "recommendationScore": None})
        if item.participationMode != "UNAVAILABLE" else item
        for _, item in sorted(locations.items())
    ]


def check_mission_lists(f, *, completed=None):
    recommended = api(f.client.get("/api/v1/missions?view=recommended", headers=f.player))
    manual = api(f.client.get("/api/v1/missions?view=manual", headers=f.player))
    require([item["sensorId"] for item in recommended["items"]] == [sid(n) for n in RECOMMENDATIONS]
            and all(item["participationMode"] == "RECOMMENDED" for item in recommended["items"]),
            "Unexpected filming recommendations")
    require([item["sensorId"] for item in manual["items"]] == [sid(n) for n in sorted(VISIBLE)]
            and all(item["participationMode"] == "MANUAL_ONLY" for item in manual["items"]),
            "Unexpected direct selection list")
    for listing in (recommended, manual):
        for item in listing["items"]:
            if item["sensorId"] == completed:
                require(not item["eligible"] and item["unavailableReason"] == "MISSION_COOLDOWN",
                        "Expected cooldown after completion")
            else:
                require(item["eligible"], f"Unexpectedly unavailable: {item['sensorId']}")
    return recommended["listId"], manual["listId"]


def check_reward(reward, expected):
    monster = reward["monster"]
    require(monster["speciesId"] == expected and monster["grade"] == "LEGEND" and monster["isNew"],
            f"Unexpected reward for {expected}")
    print("  NEW", expected)


def filming_login(csrf, invalid=False):
    nonce = secrets.token_urlsafe(18)
    headers = dict(admin_auth.PRIVATE_HEADERS)
    headers["Content-Security-Policy"] += f"; style-src 'nonce-{nonce}'"
    message = '<p role="alert">아이디 또는 비밀번호를 확인하세요.</p>' if invalid else ""
    return HTMLResponse(
        f"""<!doctype html><html lang="ko"><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>SenseLoop 관리자</title>
        <style nonce="{nonce}">
        body {{font:16px/1.6 system-ui,sans-serif;color:#202b3b;background:#f2f5f8;margin:10vh auto;
              max-width:26rem;padding:1rem}}
        h1 {{font-size:1.5rem}} form {{display:grid;gap:1rem;padding:1.5rem;background:white;border-radius:1rem}}
        input,button {{box-sizing:border-box;width:100%;font:inherit;padding:.6rem;border:1px solid #abb6c4;
                      border-radius:.5rem}} button {{background:#263a57;color:white;cursor:pointer}}
        [role=alert] {{color:#ad1830}}
        </style>
        <h1>SenseLoop 관리자</h1>{message}
        <form action="/admin/login" method="post">
        <label>아이디 <input name="username" value="demo" autocomplete="username" readonly></label>
        <label>비밀번호 <input type="password" name="password" autocomplete="off" required autofocus></label>
        <input type="hidden" name="csrfToken" value="{escape(csrf, quote=True)}">
        <button type="submit">로그인</button></form></html>""",
        status_code=401 if invalid else 200, headers=headers)


def filming_app():
    from fastapi.responses import RedirectResponse
    from starlette.middleware.trustedhost import TrustedHostMiddleware

    # This runner serves plain HTTP on loopback only. Keep the production cookie names isolated.
    admin_auth.PREAUTH_COOKIE = "sl_filming_preauth"
    admin_auth.SESSION_COOKIE = "sl_filming_session"
    admin_auth.COOKIE_ATTRIBUTES = {**admin_auth.COOKIE_ATTRIBUTES, "secure": False}
    admin_auth.render_login = filming_login

    @main.app.middleware("http")
    async def open_dashboard(request, call_next):
        # The list API also serves a minimal HTML table. Use the production dashboard
        # for browser navigation, leaving JSON clients and operation routes untouched.
        if (request.method == "GET" and request.url.path in ("/", "/admin/sensors", "/admin/sensors/")
                and admin_auth.wants_html(request)):
            query = dict(request.query_params)
            if query.get("need") == "NULL":
                query["need"] = "UNKNOWN"
            if query.get("sort") == "gap":
                query["sort"] = "gap_longest"
            target = "/admin/" + ("?" + urlencode(query) if query else "")
            return RedirectResponse(target, status_code=303, headers={"Cache-Control": "no-store", "Vary": "Accept"})
        response = await call_next(request)
        if request.url.path == "/admin/login" and response.status_code == 303 and (
            response.headers.get("location") == "/admin/sensors"
        ):
            response.headers["location"] = "/admin/"
        return response

    return TrustedHostMiddleware(main.app, allowed_hosts=["localhost", "127.0.0.1"])


def check_login(client, password):
    browser = {"accept": "text/html,application/xhtml+xml,*/*;q=0.8"}
    login = client.get("/admin/sensors", headers=browser, follow_redirects=True)
    require(login.status_code == 200 and 'value="demo"' in login.text, "Missing demo login")
    nonce = re.search(r'<style nonce="([^"]+)">', login.text)[1]
    require(f"'nonce-{nonce}'" in login.headers["content-security-policy"], "Login styles blocked")
    csrf = re.search(r'name="csrfToken" value="([^"]+)"', login.text)[1]
    fields = {"username": "demo", "password": password, "csrfToken": csrf}
    bad_csrf = client.post("/admin/login", data={**fields, "csrfToken": "wrong"})
    require(bad_csrf.status_code == 403, "Invalid login token accepted")
    rejected = client.post("/admin/login", data={**fields, "password": "wrong-" + password})
    require(rejected.status_code == 401 and 'role="alert"' in rejected.text, "Invalid password accepted")
    response = client.post("/admin/login", data=fields, follow_redirects=True)
    require(response.status_code == 200 and response.url.path == "/admin/" and
            'id="campus-map"' in response.text, "HTTP login or redirect failed")
    for path in ("/", "/admin/sensors", "/admin/sensors/", "/admin/"):
        page = client.get(path, headers=browser, follow_redirects=True)
        require(page.status_code == 200 and page.url.path == "/admin/" and all(
            marker in page.text for marker in ("캠퍼스 센서 현황", "<style>", 'id="sensor-list"',
                                                "필터 및 정렬", 'id="campus-map"')
        ), f"Missing dashboard at {path}")
    filtered = client.get("/admin/sensors?state=CAUTION", headers=browser, follow_redirects=True)
    require(filtered.status_code == 200 and "지도에 2대 / 조회 결과 2대" in filtered.text, "Lost state filter")
    listing = client.get("/admin/sensors", headers={"accept": "application/json"})
    require(len(api(listing)["items"]) == 34 and "X-CSRF-Token" in listing.headers, "Sensor API changed")


def check_logout(client):
    page = client.get("/admin/")
    csrf = re.search(r'name="csrfToken" value="([^"]+)"', page.text)[1]
    response = client.post("/admin/logout", data={"csrfToken": csrf})
    after = client.get("/admin/", headers={"accept": "text/html"})
    require(response.status_code == after.status_code == 303 and after.headers.get("location") == "/admin/login",
            "Admin logout failed")
    print("  Admin HTTP login, map, refresh and logout OK")


def rehearse(client, points, serve, password):
    f = SessionAndAdminApiTest()
    f.client = client
    f.clock = ORIGIN
    # Set the type of each *synthetic* gas channel explicitly. Production does not infer it from co2.
    def known_channel(row, when):
        kind = "ECO2" if row["mode"] == "mobile" and row["sensor"] in OPENSRC.values() else "CO2"
        return assess_history(row, when, gas_kind=kind)
    with patch("direct_history_pipeline.assess_history", known_channel):
        mock_inputs(points, ORIGIN)
    with patch.object(main, "now", lambda: stamp(f.clock)):
        for n in [32, *sorted(NORMAL | {10})]:
            f.clock = ORIGIN - timedelta(minutes=60 if n == 32 else 12)
            f.player = f.register()
            play(f, n, points, ghost=n == 32)
        f.clock = ORIGIN
        seed_players()
        check_login(client, password)
        verify(f, 0)
        if serve:
            check_logout(client)
            return
        f.player = f.register()
        check_account(f, ABSENT)
        recommended_id, _ = check_mission_lists(f)
        reward = play(f, 7, points, list_id=recommended_id)
        check_reward(reward, EARTH)
        verify(f, 1)
        check_account(f, {GHOST})
        upgrade = api(client.post("/api/v1/me/pickaxe/upgrades", headers=f.player,
                                  json={"requestId": str(uuid4()), "expectedLevel": 2}))
        require(upgrade["level"] == 2 and upgrade["chargedUnits"] == 300000000, str(upgrade))
        _, manual_id = check_mission_lists(f, completed=sid(7))
        reward = play(f, 32, points, ghost=True, level=2, list_id=manual_id)
        check_reward(reward, GHOST)
        with closing(main.open_database()) as db:
            for sensor, list_id in ((sid(7), recommended_id), (sid(32), manual_id)):
                start_record = main.mission_audit.start_history(db, sensor, 1)[0]
                require(start_record["listId"] == list_id and start_record["link"] == "EXPLICIT",
                        f"Missing mission list audit for {sensor}")
        verify(f, 2)
        check_account(f, set())
        check_logout(client)
        print("PASS | Synthetic rehearsal only. No external requests.")


def serve_local(local_app, points, password):
    import uvicorn
    stop = threading.Event()

    def worker():
        next_map = ORIGIN + timedelta(seconds=61)
        while not stop.wait(2):
            t = now()
            try:
                if t >= next_map:
                    mock_inputs(points, t, first=False)
                    next_map = t + timedelta(seconds=61)
                run_analysis_cycle(main.database_path(), clock=lambda: t, publish=publish_analysis)
            except Exception:
                import traceback
                traceback.print_exc()
    thread = threading.Thread(target=worker, daemon=True)
    thread.start()
    print(f"FILMING ONLY | {ADMIN_URL}/admin/ | User demo | Password {password}", flush=True)
    try:
        uvicorn.run(local_app, host="127.0.0.1", port=8765, access_log=False)
    finally:
        stop.set()
        thread.join()


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--backend", type=Path, default=Path("backend"))
    args.add_argument("--coords", type=Path, help="coordinates.json containing the 27 campus sensors")
    args.add_argument("--stage-at-07", action="store_true", help="simulate sensor 32 near sensor 07 for one-site filming")
    mode = args.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--serve", action="store_true")
    opt = args.parse_args()
    backend = opt.backend.resolve()
    require((backend / "admin_campus_map.py").is_file(), "Run from the project root with PR #80 included.")
    sys.path[:0] = [str(backend), str(backend / "tests")]
    require(not os.environ.get("SENSELOOP_DB"), "Run from a fresh shell without SENSELOOP_DB.")
    with TemporaryDirectory(prefix="senseloop-filming-") as tmp:
        target = Path(tmp).resolve() / "filming.sqlite3"
        for key in ("SENSELOOP_ANALYSIS_SETTINGS", "SENSELOOP_DIRECT_MAX_LAG_SECONDS",
                    "SENSELOOP_CORE_RULE_VERSION", "SENSELOOP_SENSOR_REGISTRY"):
            os.environ.pop(key, None)
        os.environ.update(SENSELOOP_DB=str(target), SENSELOOP_DEMO_MISSIONS="0", ADMIN_ID="demo",
                          SENSELOOP_TOKEN_KEY=secrets.token_hex(32))
        import admin_campus_map, admin_sensor_view, game_economy, main
        import admin_auth
        from main import mission_list_items as default_mission_lists
        from analysis_recheck_worker import publish_analysis
        from analysis_reevaluation import run_analysis_cycle
        from analysis_snapshot import read_analysis_snapshot
        from direct_history_pipeline import collect_direct_window
        from fastapi.responses import HTMLResponse
        from fastapi.testclient import TestClient
        from mobile_history_pipeline import collect_mobile_window
        from research_map import sync_map
        from sensor_analysis.history import assess_history, OPENSRC
        from test_ble_measurement_time import packet
        from test_sensor_read_model import HistorySource
        from test_session_admin_api import SessionAndAdminApiTest

        require(main.database_path().resolve() == target and not target.exists(), "Expected a fresh, private DB")
        salt, password = secrets.token_bytes(16), secrets.token_hex(8)
        os.environ["SENSELOOP_ADMIN_PASSWORD_HASH"] = salt.hex() + "$" + admin_auth.hash_password(password, salt)
        points = coords(opt.coords, opt.stage_at_07)
        ORIGIN = now().replace(microsecond=0)
        print("Coordinates:", "file" if opt.coords else "synthetic", "| staged 32:", opt.stage_at_07)
        main.mission_list_items = filming_mission_lists
        local_app = filming_app()
        client = TestClient(local_app, base_url=ADMIN_URL, follow_redirects=False)
        try:
            rehearse(client, points, opt.serve, password)
        finally:
            client.close()
        if opt.serve:
            serve_local(local_app, points, password)
