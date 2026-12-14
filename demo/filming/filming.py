"""SenseLoop filming companion. Run from a separate checkout, never on OCI.
No deployment, site credentials, real network collectors, or existing database.
"""
from __future__ import annotations

import argparse
from collections import Counter
from contextlib import closing
from datetime import datetime, timedelta, timezone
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
ABSENT = {"normal-ghost", "normal-earth"}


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
        lat, lon = points[7]
        points[32] = (lat, lon + 0.00012)  # Simulated stop, ~11 m east of 07.
        main.MAP_LOCATION_NAMES["sensor 32"] = "시연용 가상 지점 (32)"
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


def play(f, n, points, *, ghost=False, level=1):
    # Normal API and evidence checks. Only the in-process rehearsal uses synthetic frames and clock.
    session = f.start(sensor=sid(n))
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
        db.execute("CREATE TABLE filming_catalog(species TEXT PRIMARY KEY, grade TEXT, element TEXT)")
        db.executemany("INSERT INTO filming_catalog VALUES (?,?,?)", [
            (s, grade, element) for grade in game_economy.PRODUCTION_RATE for element in game_economy.CATALOG
            if (s := grade.lower() + "-" + element.lower()) not in ABSENT])
        db.execute("""CREATE TRIGGER filming_start AFTER INSERT ON accounts BEGIN
            INSERT INTO game_wallet_transactions (user_id, kind, units, occurred_at, source_id)
                VALUES (NEW.user_id,'FILMING_FIXTURE',1000000000,NEW.created_at,'demo');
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
        expected[32] = "INSPECTION_CANDIDATE"
    if stage == 2:
        expected[7] = "NORMAL"
    diff = {sid(n): rows[sid(n)] for n in expected if expected[n] != states[n]}
    require(not diff, "Unexpected analysis: " + str(list(diff.items())[:1])[:2200])
    require("DIRECT_STALE" in reasons[32] and
            ("BLE_NO_OBSERVATION_REPEATED" if stage else "BLE_NO_OBSERVATION_SINGLE") in reasons[32], str(reasons))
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


def check_account(f, count):
    def me(path):
        return api(f.client.get("/api/v1/me/" + path, headers=f.player))
    game = me("game")
    slots = me("collection")["slots"]
    found = sum(s["discovered"] for s in slots)
    require(found == count == game["ownedCount"], "Collection or storage mismatch")
    if count == 10:
        require(1_000_000_000 <= game["balanceUnits"] < 1_000_100_000 and game["pickaxeLevel"] == 1, str(game))
        eligible = api(f.client.get("/api/v1/missions?view=all", headers=f.player))["items"]
        require({m["sensorId"] for m in eligible if m["eligible"]} == {sid(n) for n in VISIBLE}, "Wrong missions")
    print(f"  Collection {found}/12 | pickaxe Lv.{game['pickaxeLevel']} | wallet {game['balanceUnits']/100000:,.3f}")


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
        login = client.get("/admin/login")
        csrf = re.search(r'name="csrfToken" value="([^"]+)"', login.text)[1]
        response = client.post("/admin/login", data={"username": "demo", "password": password, "csrfToken": csrf})
        require(response.status_code == 303, "Test login failed")
        verify(f, 0)
        if serve:
            return
        f.player = f.register()
        check_account(f, 10)
        reward = play(f, 32, points, ghost=True)
        require(reward["monster"]["speciesId"] == "normal-ghost" and reward["monster"]["isNew"], str(reward))
        verify(f, 1)
        check_account(f, 11)
        upgrade = api(client.post("/api/v1/me/pickaxe/upgrades", headers=f.player,
                                  json={"requestId": str(uuid4()), "expectedLevel": 2}))
        require(upgrade["level"] == 2 and upgrade["chargedUnits"] == 300000000, str(upgrade))
        reward = play(f, 7, points, level=2)
        require(reward["monster"]["speciesId"] == "normal-earth" and reward["monster"]["isNew"], str(reward))
        verify(f, 2)
        check_account(f, 12)
        print("PASS | Synthetic rehearsal only. No external requests.")


def serve_local(points, password):
    import uvicorn
    from starlette.middleware.trustedhost import TrustedHostMiddleware
    local_app = TrustedHostMiddleware(main.app, allowed_hosts=["localhost", "127.0.0.1"])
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
    print("FILMING ONLY | http://localhost:8765/admin/ | User demo | Password", password, flush=True)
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
        from admin_auth import hash_password
        from analysis_recheck_worker import publish_analysis
        from analysis_reevaluation import run_analysis_cycle
        from analysis_snapshot import read_analysis_snapshot
        from direct_history_pipeline import collect_direct_window
        from fastapi.testclient import TestClient
        from mobile_history_pipeline import collect_mobile_window
        from research_map import sync_map
        from sensor_analysis.history import assess_history, OPENSRC
        from test_ble_measurement_time import packet
        from test_sensor_read_model import HistorySource
        from test_session_admin_api import SessionAndAdminApiTest

        require(main.database_path().resolve() == target and not target.exists(), "Expected a fresh, private DB")
        salt, password = secrets.token_bytes(16), secrets.token_hex(8)
        os.environ["SENSELOOP_ADMIN_PASSWORD_HASH"] = salt.hex() + "$" + hash_password(password, salt)
        points = coords(opt.coords, opt.stage_at_07)
        ORIGIN = now().replace(microsecond=0)
        # Override only the mission-grade draw in this process. Tokens and passwords stay random.
        main.secrets = SimpleNamespace(randbelow=lambda limit: 0)
        print("Coordinates:", "file" if opt.coords else "synthetic", "| staged 32:", opt.stage_at_07)
        client = TestClient(main.app, base_url="https://testserver", follow_redirects=False)
        try:
            rehearse(client, points, opt.serve, password)
        finally:
            client.close()
        if opt.serve:
            serve_local(points, password)
