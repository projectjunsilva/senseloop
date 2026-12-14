"""Authenticated, read-only sensor dashboard for the existing FastAPI app."""

import os
import secrets
import sqlite3
from collections import Counter
from contextlib import closing
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from html import escape, unescape
from pathlib import Path
from string import Template
from typing import Callable, Literal
from urllib.parse import urlencode

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import HTMLResponse
from fastapi.security import HTTPBasic, HTTPBasicCredentials

from admin_auth import AdminError, authenticated_session
from admin_campus_map import ASPECT_RATIO, BASEMAP_HTML, SCRIPT_HASH, SCRIPT_HTML, position
from admin_measurement_history import render_measurement_history
from admin_field_missions import render_field_mission_details
from admin_quality_view import reason_label, render_quality_detail
from analysis_policy import SETTINGS, AnalysisPolicyMismatch
from analysis_snapshot import CHECKPOINT_ERRORS, configured_max_sync_lag, evaluate_sensor, mode_label, read_analysis_inputs
from measurement_quality_store import read_recent_quality_transitions
from direct_history_pipeline import KST
from direct_status import DIRECT_ABSENCE_SECONDS
from map_read_model import coordinate_info
from research_map import read_map_snapshot
from sensor_measurement_history import read_direct_measurement_history, read_measurement_history
from sensor_analysis.history import canonical_sensor, number
from sensor_read_model import (
    ANALYSIS_RULE_VERSION, DirectSnapshot, has_table,
)

from admin_reason_history import parse_history_query, render_admin_reason_history

basic = HTTPBasic(auto_error=False, realm="SenseLoop Admin")
template = Template(Path(__file__).with_name("admin_sensors.html").read_text(encoding="utf-8"))
LEVEL_NAMES = {"LOW": "낮음", "MEDIUM": "중간", "HIGH": "높음", None: "미산출"}
STATE_NAMES = {"NORMAL": "정상", "CAUTION": "주의", "INSPECTION_CANDIDATE": "점검 후보", "PENDING": "판정 보류"}
DETAIL_PANELS = {
    "overview": "개요",
    "measurements": "측정값",
    "quality": "품질 판정",
    "reasons": "판정 이력",
    "field": "현장 검증",
}


def threshold_label(seconds):
    if seconds % 3600 == 0:
        return f"{seconds // 3600}시간"
    if seconds % 60 == 0:
        return f"{seconds // 60}분"
    return f"{seconds}초"


REASON_NAMES = {
    "DIRECT_DELAYED": f"Direct 지연 · {threshold_label(SETTINGS.direct_delayed_seconds)} 이상",
    "DIRECT_STALE": f"Direct 장시간 미갱신 · {threshold_label(SETTINGS.direct_stale_seconds)} 이상",
    "DIRECT_LONG_ABSENCE": "Direct 36시간 이상 미수신 확인",
    "BLE_NO_OBSERVATION_SINGLE": "적격 BLE 미수신",
    "BLE_NO_OBSERVATION_REPEATED": "독립 반복 BLE 미수신",
    "BLE_DATA_STALE": f"BLE 측정 노후 · 관측 당시 {threshold_label(SETTINGS.ble_stale_seconds)} 이상",
    "HISTORY_NOT_CHECKED": "아직 수집 확인 이력 없음",
    "HISTORY_CONNECTION_FAILED": "연구실 연결 실패",
    "HISTORY_DEFERRED": "공통 수집 대기로 최신 조회 보류",
    "HISTORY_SYNC_DELAYED": "자료 확인 지연",
    "INVALID_HISTORY_RESPONSE": "연구실 응답 형식 오류",
}


def require_admin(credentials: HTTPBasicCredentials | None = Depends(basic)) -> None:
    username = os.environ.get("ADMIN_ID")
    password = os.environ.get("ADMIN_PASSWORD")
    if not username or not password:
        raise HTTPException(503, "관리자 인증 설정이 필요합니다.")
    if credentials is not None:
        user_ok = secrets.compare_digest(credentials.username.encode(), username.encode())
        password_ok = secrets.compare_digest(credentials.password.encode(), password.encode())
        if user_ok and password_ok:
            return
    raise HTTPException(401, "관리자 인증이 필요합니다.", {"WWW-Authenticate": 'Basic realm="SenseLoop Admin"'})


def display_time(stamp: datetime | None, empty: str = "미확인") -> str:
    return stamp.astimezone(KST).strftime("%Y-%m-%d %H:%M:%S") if stamp else empty


def cell_time(stamp: datetime | None) -> str:
    """List cells show a missing time in a lighter colour so recorded times stand out."""
    return display_time(stamp) if stamp else '<span class="none">미확인</span>'


def display_reason(reason: str) -> str:
    return escape(REASON_NAMES.get(reason, reason))


# Display-only choices: do not change sensor analysis or game scores.
NEED_OPTIONS = {"ALL": "전체", "HIGH": "높음", "MEDIUM": "중간", "LOW": "낮음", "UNKNOWN": "미산출"}
STATE_OPTIONS = {"ALL": "전체", **STATE_NAMES}
REASON_OPTIONS = {
    "ALL": "전체",
    **{code: REASON_NAMES[code] for code in (
        "DIRECT_DELAYED", "DIRECT_STALE", "DIRECT_LONG_ABSENCE", "BLE_NO_OBSERVATION_SINGLE",
        "BLE_NO_OBSERVATION_REPEATED", "BLE_DATA_STALE",
    )},
    "MEASUREMENT_ERROR": "일시 측정 오류 (모든 경로)",
    "PERSISTENT_MEASUREMENT_ERROR": "지속 측정 오류 (모든 경로)",
    "TIMESTAMP_ERROR": "측정 시각 오류 (모든 경로)",
}
DIRECT_SYNC_OPTIONS = {
    "ALL": "전체", "VALID": "유효 측정 확인", "EMPTY": "조회 완료 · 해당 구간 유효 이력 없음",
    "UNAVAILABLE": "연결 실패·자료 확인 지연 등", "NOT_CHECKED": "수집 확인 이력 없음",
}
GAP_OPTIONS = {
    "ALL": "전체", "UNDER_48H": "48시간 미만", "AT_LEAST_48H": "48시간 이상",
    "NO_HISTORY": "완료 이력 없음",
}
SORT_OPTIONS = {
    "sensor": "센서 번호 오름차순", "need": "재확인 필요도 높은 순",
    "direct_oldest": "마지막 Direct 오래된 순",
    "direct_newest": "마지막 Direct 최신 순", "gap_longest": "현장 공백 긴 순",
}
NEED_ORDER = {"HIGH": 0, "MEDIUM": 1, "LOW": 2, None: 3}
FIELD_GAP_THRESHOLD_MS = 48 * 60 * 60 * 1000


@dataclass(frozen=True)
class SensorListRow:
    sensor: str
    state: str
    level: str | None
    active_reasons: frozenset[str]
    direct: DirectSnapshot
    field_gap_ms: int | None
    html: str
    map_direct: tuple[str, str] = ("측정값 없음", "측정 시각 미확인")
    reason_summary: str = ""

    @property
    def direct_sync(self) -> str:
        if self.direct.latest_available:
            return "VALID" if self.direct.window_has_measurement else "EMPTY"
        return "NOT_CHECKED" if self.direct.unavailable_reason == "HISTORY_NOT_CHECKED" else "UNAVAILABLE"

    @property
    def gap(self) -> str:
        if self.field_gap_ms is None:
            return "NO_HISTORY"
        return "AT_LEAST_48H" if self.field_gap_ms >= FIELD_GAP_THRESHOLD_MS else "UNDER_48H"


def matches_filters(row: SensorListRow, *, need: str, state: str,
                    reason: str, direct_sync: str, gap: str) -> bool:
    return (
        need in ("ALL", row.level or "UNKNOWN")
        and state in ("ALL", row.state)
        and (reason == "ALL" or reason in row.active_reasons)
        and direct_sync in ("ALL", row.direct_sync)
        and gap in ("ALL", row.gap)
    )


def sort_rows(rows: list[SensorListRow], sort: str) -> list[SensorListRow]:
    def key(row: SensorListRow):
        number = int(row.sensor.split()[-1])
        if sort == "need":
            return NEED_ORDER[row.level], number
        if sort in ("direct_oldest", "direct_newest"):
            stamp = row.direct.last_direct_at
            direction = 1 if sort == "direct_oldest" else -1
            return stamp is None, direction * stamp.timestamp() if stamp is not None else 0, number
        if sort == "gap_longest":
            gap = row.field_gap_ms
            return gap is None, -gap if gap is not None else 0, number
        return (number,)
    return sorted(rows, key=key)


def display_gap(gap_ms: int | None) -> str:
    if gap_ms is None:
        return "완료 이력 없음"
    hours, remaining = divmod(gap_ms // 1000, 3600)
    minutes, seconds = divmod(remaining, 60)
    return f"{hours}시간 {minutes}분 {seconds}초 경과"


def admin_link(query: dict[str, str], sensor: str | None = None) -> str:
    params = {**query, "sensor": sensor} if sensor is not None else query
    return "/admin/?" + escape(urlencode(params), quote=True)


def options_html(options: dict[str, str], selected: str) -> str:
    return "".join(
        f'<option value="{escape(key)}"{" selected" if key == selected else ""}>{escape(label)}</option>'
        for key, label in options.items()
    )


def render_detail(sensor, state, level, query, panel, contents):
    links = []
    for key, label in DETAIL_PANELS.items():
        current = ' aria-current="page"' if key == panel else ""
        url = admin_link({**query, "panel": key}, sensor)
        links.append(f'<a href="{url}"{current}>{label}</a>')
    return (
        '<section class="sensor-detail" aria-labelledby="sensor-detail-title">'
        '<div class="sensor-heading">'
        f'<h2 id="sensor-detail-title">{sensor}</h2>'
        f'<span class="state {state.lower()}">{STATE_NAMES[state]}</span>'
        f'<span class="need {(level or "UNKNOWN").lower()}">재확인 {LEVEL_NAMES[level]}</span>'
        f'<a href="{admin_link(query)}#sensor-list" class="close-detail">상세 닫기</a></div>'
        f'<nav class="detail-tabs" aria-label="센서 상세 항목">{"".join(links)}</nav>'
        f'<div class="panel-content">{contents}</div></section>'
    )


def render_findings(labels, empty_label):
    """Labels have already been escaped when building the display values."""
    if not labels:
        return f'<p class="muted">{empty_label}</p>'
    return '<ul class="findings">' + "".join(f"<li>{label}</li>" for label in labels) + "</ul>"


def map_direct_display(snapshot, sensor, now, history):
    row = snapshot["sensors"][sensor]["direct"]
    if row is None:
        return "측정값 없음", "Map 응답에 Direct 측정 없음" if snapshot["last_success_at"] else "Map 조회 대기"

    raw = row["raw"]
    temp, gas = number(raw["temperature"]), number(raw["co2"])
    values = " · ".join(label for label in (
        f"{temp} °C" if temp is not None else "",
        f"{gas} ppm" if gas is not None else "",
    ) if label)
    measured_at = datetime.fromisoformat(row["measured_at"]) if row["measured_at"] else None
    labels = [display_time(measured_at, "측정 시각 미확인")]
    if not row["present_in_latest_success"] or snapshot["status"] == "FAILED":
        labels.append("보존된 값")
    if measured_at and (now - measured_at >= timedelta(minutes=5) or row["source_fresh"] is False):
        labels.append("이전 측정")
    if history.map_conflict:
        labels.append("Map·History 불일치")
    elif (history.absence_since is None and measured_at
          and now - measured_at >= timedelta(seconds=DIRECT_ABSENCE_SECONDS)
          and snapshot["latest_available"] and row["present_in_latest_success"]
          and timedelta(0) <= now - datetime.fromisoformat(snapshot["last_success_at"]) <= timedelta(minutes=5)):
        history_recent = history.last_direct_at and now - history.last_direct_at < timedelta(seconds=DIRECT_ABSENCE_SECONDS)
        labels.append("Map·History 불일치" if history_recent else "확인 필요 · Map 장기 미갱신, History 확인 대기")
    return values or "측정값 없음", " · ".join(labels)


def render_overview(status, direct_sync, ble_observed, last_completed, gap, findings, missing, map_direct):
    sync_note = direct_sync
    if not status.latest_available and status.last_direct_at:
        sync_note = f'<span class="warning">{direct_sync} · 이전 측정값 표시</span>'
    metrics = (
        ("연구실 최신 Direct (Map)", *map(escape, map_direct)),
        ("마지막 Direct 측정", display_time(status.last_direct_at), sync_note),
        ("최근 적격 BLE 관측 (사건 A)", ble_observed, "현장 관측 시각"),
        ("마지막 미션 최종 완료 (사건 B)", last_completed, gap),
    )
    cards = "".join(
        f'<div><dt>{label}</dt><dd>{value}</dd><dd class="muted">{note}</dd></div>'
        for label, value, note in metrics
    )
    return (
        '<section class="detail overview"><h3>현재 판정</h3>'
        '<div class="overview-grid"><section class="active-findings"><h4>활성 사유</h4>'
        f'{findings}</section>'
        '<section><h4>정보 부족</h4>'
        f'{render_findings([escape(label) for label in missing], "추가로 필요한 근거 없음")}'
        '</section></div>'
        '<h3>최근 기록 <small>한국 시각 (KST)</small></h3>'
        f'<dl class="metrics">{cards}</dl>'
        '<details class="disclosure"><summary>운영 및 분석 기준</summary><dl>'
        '<dt>운영 Gate</dt><dd>Backend 운영 정보 미연결 · 참여 가능 판단 아님</dd>'
        f'<dt>분석 규칙</dt><dd>{ANALYSIS_RULE_VERSION}</dd>'
        '</dl></details></section>'
    )


def render_state_counts(rows):
    counts = Counter(row.state for row in rows)
    return "".join(
        f'<li class="count {key.lower()}">{STATE_NAMES[key]} <strong>{counts[key]}대</strong></li>'
        for key in ("INSPECTION_CANDIDATE", "CAUTION", "PENDING", "NORMAL")
    )


def render_state_stats(states):
    """Whole-campus counts; each links to the list filtered to that state."""
    counts = Counter(states)
    return "".join(
        f'<li class="{key.lower()}"><a href="/admin/?state={key}#sensor-list"'
        f' aria-label="{STATE_NAMES[key]} {counts[key]}대 목록 보기">'
        f'<span class="stat-label">{STATE_NAMES[key]}</span>'
        f'<b>{counts[key]}<small>대</small></b></a></li>'
        for key in ("INSPECTION_CANDIDATE", "CAUTION", "PENDING", "NORMAL")
    )


def render_high_link(high_count):
    calm = "" if high_count else " calm"
    return (f'<a class="alert-link{calm}" href="/admin/?need=HIGH&amp;sort=need#sensor-list">'
            f'재확인 높음 <strong>{high_count}대</strong></a>')


def render_pager(rows, selected, query):
    if not selected:
        return ""
    ids = [row.sensor for row in rows]
    if selected not in ids:
        return '<p class="outside">선택한 센서는 현재 필터 결과에 없습니다. <a href="#sensor-list">목록 보기</a></p>'
    index = ids.index(selected)

    def step(target, label):
        if not 0 <= target < len(ids):
            return f'<span aria-disabled="true">{label}</span>'
        url = admin_link(query, ids[target])
        return f'<a href="{url}" aria-label="{label} {ids[target]}">{label}</a>'

    return (
        '<nav class="pager" aria-label="조회 순서로 센서 이동">'
        f'{step(index - 1, "← 이전")}<b>{index + 1} / {len(ids)}</b>{step(index + 1, "다음 →")}</nav>'
    )


def render_applied(query):
    fields = (
        ("state", "상태", STATE_OPTIONS), ("need", "재확인", NEED_OPTIONS),
        ("reason", "사유", REASON_OPTIONS), ("direct_sync", "Direct", DIRECT_SYNC_OPTIONS),
        ("gap", "현장 공백", GAP_OPTIONS), ("sort", "정렬", SORT_OPTIONS),
    )
    links = []
    for key, label, options in fields:
        default = "sensor" if key == "sort" else "ALL"
        if query[key] == default:
            continue
        name = escape(f"{label} · {options[query[key]]}")
        url = admin_link({**query, key: default})
        links.append(f'<a href="{url}#sensor-list" aria-label="{name} 해제">{name} ×</a>')
    return "".join(links)


def render_board(rows, query, selected):
    """Keep each sensor in numeric order even when the table is sorted by urgency."""
    tiles = []
    for row in sort_rows(rows, "sensor"):
        number = row.sensor.split()[-1]
        label = f"{row.sensor} · {STATE_NAMES[row.state]} · 재확인 {LEVEL_NAMES[row.level]}"
        current = ' aria-current="true"' if row.sensor == selected else ""
        tiles.append(
            f'<a class="tile {row.state.lower()}" href="{admin_link(query, row.sensor)}"'
            f' aria-label="{label}" title="{label}"{current}>{number}</a>'
        )
    if not tiles:
        return ""
    return '<nav class="board" aria-label="번호순 센서 바로가기">' + "".join(tiles) + "</nav>"


def render_campus_map(rows, map_snapshot, query, selected):
    pins = []
    excluded = []
    filters = {k: v for k, v in query.items() if k not in ("panel", "rh_days")}
    counts = Counter()
    coordinate_labels = {"MISSING": "좌표 없음", "INVALID": "좌표 오류", "CONFLICT": "좌표 충돌"}
    for row in rows:
        info = coordinate_info(map_snapshot, row.sensor)
        status = info["coordinateStatus"]
        point = position(info["latitude"], info["longitude"]) if status == "AVAILABLE" else None
        overview = admin_link({**filters, "panel": "overview"}, row.sensor) + "#sensor-detail-title"
        if not point:
            counts["outside" if status == "AVAILABLE" else "unavailable"] += 1
            reason = coordinate_labels.get(status, "지도 범위 밖")
            excluded.append(f'<li><a class="missing-link" href="{overview}">{row.sensor}</a><span>{reason}</span></li>')
            continue
        x, y = point
        label = f"{row.sensor} · {STATE_NAMES[row.state]}"
        current = ' aria-current="true"' if row.sensor == selected else ""
        values, measured = row.map_direct
        pins.append(
            f'<a class="campus-pin {row.state.lower()}" href="{overview}"'
            f' style="--pin-x:{x:.4f}%;--pin-y:{y:.4f}%"'
            f' data-values="{escape(values)}" data-measured="{escape(measured)}"'
            f' data-history="{display_time(row.direct.last_direct_at)}"'
            f' data-reason="{escape(row.reason_summary)}" data-need="{LEVEL_NAMES[row.level]}"'
            f' aria-label="{label}"{current}>{row.sensor.split()[-1]}</a>'
        )
        counts[row.state] += 1

    header = (
        '<section class="card campus-map" id="campus-map" aria-labelledby="campus-map-title">'
        '<div class="campus-map-head"><h3 id="campus-map-title">캠퍼스 지도</h3>'
        f'<p class="muted">지도에 {len(pins)}대 / 조회 결과 {len(rows)}대'
        + (f' · 좌표 미확인 {counts["unavailable"]}대' if counts["unavailable"] else "")
        + (f' · 지도 범위 밖 {counts["outside"]}대' if counts["outside"] else "")
        + "</p></div>"
    )
    empty = ('<p class="muted">현재 조회 결과에 지도에 표시할 수 있는 센서가 없습니다.</p>'
             if not pins else "")
    legend = []
    for key in ("INSPECTION_CANDIDATE", "CAUTION", "PENDING", "NORMAL"):
        active = query["state"] == key
        target = {**query, "state": "ALL" if active else key}
        if selected:
            target["sensor"] = selected
        action = "필터 해제" if active else "필터 적용"
        name = STATE_NAMES[key]
        legend.append(
            f'<li class="{key.lower()}"><a href="{admin_link(target)}#campus-map"'
            f' aria-current="{str(active).lower()}" aria-label="{name} {counts[key]}대 {action}">'
            f'<span>{name}</span><strong>{counts[key]}대</strong></a></li>'
        )
    missing = (
        '<details class="campus-missing"><summary>지도 미표시 ' + str(len(excluded)) + '대</summary>'
        f'<ul>{"".join(excluded)}</ul></details>'
    ) if excluded else ""
    return (
        header + empty + '<div class="campus-map-body">'
        '<div class="campus-map-stage">'
        f'<div class="campus-map-viewport" role="region" aria-label="캠퍼스 지도" tabindex="0"'
        f' style="aspect-ratio:{ASPECT_RATIO:.6f}">'
        '<span class="campus-north" aria-hidden="true">↑ N</span>'
        f'<div class="campus-map-content">{BASEMAP_HTML}'
        f'<nav aria-label="지도에서 센서 개요 열기">{"".join(pins)}</nav></div>'
        '<div class="campus-popup" hidden></div></div>'
        '<div class="campus-map-footer">'
        '<a class="campus-map-credit" href="https://www.openstreetmap.org/copyright">'
        '© OpenStreetMap contributors</a>'
        '<div class="campus-map-controls" role="group" aria-label="지도 배율" hidden>'
        '<button type="button" data-map-action="out" aria-label="지도 축소">−</button>'
        '<button type="button" data-map-action="in" aria-label="지도 확대">+</button>'
        '<button type="button" data-map-action="reset" aria-label="캠퍼스 전체 보기">전체</button></div>'
        '</div></div>'
        '<div class="campus-map-side">'
        f'<ul class="campus-map-legend" aria-label="지도에 표시한 센서 상태별 개수">{"".join(legend)}</ul>'
        f'{missing}</div></div></section>' + SCRIPT_HTML
    )


def render_field_summary(field, checkpoint_note, ble_observed, last_completed, gap):
    ble = field.ble_measurement
    if field.ble_checkpoint_error:
        measurement = "<dt>최근 BLE 측정 시각(시각 검증)</dt><dd>판정 보류 · 기존 근거 보존</dd>"
    elif ble is None:
        measurement = "<dt>최근 BLE 측정 시각(시각 검증)</dt><dd>미확인</dd>"
    else:
        age = f"{ble.age.total_seconds():.6f}".rstrip("0").rstrip(".")
        measurement = (
            f"<dt>최근 BLE 측정 시각(시각 검증) (KST)</dt><dd>{display_time(ble.measured_at)}</dd>"
            f"<dt>해당 측정 관측 시각 (KST)</dt><dd>{display_time(ble.observed_at)}</dd>"
            f"<dt>관측 당시 측정 경과</dt><dd>{age}초 · "
            f"{'노후 · 새 측정 확보 필요' if ble.reason else '노후 기준 미충족'}</dd>"
            f"<dt>현장 측정 근거</dt><dd>{escape(ble.session_id)} / {escape(ble.event_id)}"
            f" · {escape(ble.packet_type)}</dd>"
        )
    return (
        '<section class="detail"><h3>현장 관측과 미션 완료</h3><dl>'
        f"<dt>최근 적격 BLE 관측 (사건 A)</dt><dd>{ble_observed}</dd>"
        f"{measurement}"
        f"<dt>마지막 미션 최종 완료 (사건 B)</dt><dd>{last_completed} · {gap}</dd>"
        f"<dt>현장 BLE 분석 방식</dt><dd>{escape(checkpoint_note)}</dd>"
        "</dl></section>"
    )


def recent_missions(db: sqlite3.Connection, sensor: str) -> str:
    if not has_table(db, "attempts"):
        return ""
    rows = []
    for session_id, state, reason, completed, grade, element in db.execute(
        """SELECT session_id, status, reason,
                  json_extract(snapshot, '$.completion.completedAt'),
                  json_extract(snapshot, '$.completion.reward.monster.grade'),
                  json_extract(snapshot, '$.completion.reward.monster.element')
           FROM attempts WHERE sensor_id=? ORDER BY started_at DESC, session_id LIMIT 10""",
        (sensor,),
    ):
        stamp = display_time(datetime.fromisoformat(completed)) if state == "COMPLETED" and completed else "—"
        monster = escape(f"{grade} · {element}") if state == "COMPLETED" and grade and element else "—"
        rows.append(
            f"<tr><td>{escape(session_id)}</td><td>{escape(state)}</td>"
            f"<td>{escape(reason or '—')}</td><td>{stamp}</td><td>{monster}</td></tr>"
        )
    if not rows:
        return ""
    return (
        '<section class="detail"><h2>최근 미션 이력</h2><div class="table-wrap"><table>'
        '<thead><tr><th scope="col">세션</th><th scope="col">세션 상태</th><th scope="col">사유</th>'
        '<th scope="col">최종 완료 (KST)</th><th scope="col">확정 몬스터</th></tr></thead>'
        f'<tbody>{"".join(rows)}</tbody></table></div></section>'
    )


def create_admin_router(database_path: Callable[[], Path]) -> APIRouter:
    router = APIRouter()

    def authenticate_dashboard(request: Request, credentials: HTTPBasicCredentials | None = Depends(basic)):
        if not os.environ.get("SENSELOOP_ADMIN_PASSWORD_HASH"):
            return require_admin(credentials)
        try:
            return authenticated_session(database_path, request)[0]
        except AdminError as exc:
            if exc.response.status_code not in (401, 403):
                raise
            raise HTTPException(303, headers={"Location": "/admin/login", "Cache-Control": "no-store"}) from None

    @router.get("/admin/", response_class=HTMLResponse, include_in_schema=False)
    def sensors(
        sensor: str | None = None,
        need: Literal["ALL", "HIGH", "MEDIUM", "LOW", "UNKNOWN"] = "ALL",
        _: str | None = Depends(authenticate_dashboard),
        state: Literal["ALL", "NORMAL", "CAUTION", "INSPECTION_CANDIDATE", "PENDING"] = "ALL",
        reason: Literal[
            "ALL", "DIRECT_DELAYED", "DIRECT_STALE", "DIRECT_LONG_ABSENCE", "BLE_NO_OBSERVATION_SINGLE",
            "BLE_NO_OBSERVATION_REPEATED", "BLE_DATA_STALE", "MEASUREMENT_ERROR",
            "PERSISTENT_MEASUREMENT_ERROR", "TIMESTAMP_ERROR",
        ] = "ALL",
        direct_sync: Literal["ALL", "VALID", "EMPTY", "UNAVAILABLE", "NOT_CHECKED"] = "ALL",
        gap: Literal["ALL", "UNDER_48H", "AT_LEAST_48H", "NO_HISTORY"] = "ALL",
        sort: Literal["sensor", "need", "direct_oldest", "direct_newest", "gap_longest"] = "sensor",
        panel: Literal["overview", "measurements", "quality", "reasons", "field"] | None = None,
        rh_days: Literal["7", "30", "90", "ALL"] | None = None,
        rh_before_at: str | None = None,
        rh_before_id: int | None = None,
    ) -> HTMLResponse:
        selected = canonical_sensor(sensor)
        if sensor is not None and selected is None:
            raise HTTPException(404, "관리 대상 센서가 아닙니다.")

        try:
            reason_cursor = parse_history_query(rh_days or "7", rh_before_at, rh_before_id)
        except ValueError:
            raise HTTPException(422, "이상 사유 이력 조회 조건을 확인해 주세요.") from None

        # Accept history bookmarks that used the period/cursor before panels existed.
        active_panel = panel or ("reasons" if rh_days is not None or reason_cursor else "overview")
        query = dict(need=need, state=state, reason=reason, direct_sync=direct_sync, gap=gap, sort=sort)
        filters = {key: value for key, value in query.items() if key != "sort"}
        try:
            max_sync_lag = configured_max_sync_lag()
        except (ValueError, OverflowError):
            raise HTTPException(503, "Direct 자료 확인 지연 설정을 확인해 주세요.") from None
        file = database_path()
        target = file.resolve().as_uri() + "?mode=ro" if file.is_file() else ":memory:"
        with closing(sqlite3.connect(target, uri=True)) as db:
            db.execute("BEGIN")
            # Establish the SQLite read snapshot before picking the view time,
            # so a concurrent checkpoint publish cannot be newer than it.
            db.execute("SELECT name FROM sqlite_master LIMIT 1").fetchone()
            now = datetime.now(timezone.utc)
            try:
                direct, fields, quality = read_analysis_inputs(db, as_of=now, max_sync_lag=max_sync_lag)
            except AnalysisPolicyMismatch:
                raise HTTPException(503, "분석 설정 버전과 DB가 일치하지 않습니다. 운영 설정을 확인해 주세요.") from None
            map_snapshot = read_map_snapshot(db)
            panel_contents = ""
            if selected and active_panel == "quality":
                field = fields[selected]
                events = read_recent_quality_transitions(db, selected, as_of=now)
                if field.ble_checkpoint_error:
                    events = tuple(entry for entry in events if entry[0].scope.mode != "ble")
                if field.ble_quality is not None:
                    report = field.ble_quality.report
                    ble_events = tuple((event, report.rule_version) for event in reversed(report.transitions))
                    events = tuple(sorted((*events, *ble_events), key=lambda entry: entry[0].at, reverse=True)[:20])
                panel_contents = render_quality_detail(
                    selected, quality, events,
                    ble_references=field.ble_quality.references if field.ble_quality else None,
                    ble_checkpoint_error=CHECKPOINT_ERRORS.get(
                        field.ble_checkpoint_error, "체크포인트 확인 필요"
                    ) if field.ble_checkpoint_error else None,
                )
            elif selected and active_panel == "measurements":
                history = read_direct_measurement_history(db, selected, as_of=now)
                mobile = read_measurement_history(db, selected, mode="mobile", as_of=now)
                panel_contents = render_measurement_history(history, mobile)
            elif selected and active_panel == "reasons":
                panel_contents = render_admin_reason_history(
                    db, selected, as_of=now, days=rh_days or "7", cursor=reason_cursor,
                    query={**query, "panel": "reasons"},
                )
            elif selected and active_panel == "field":
                panel_contents = recent_missions(db, selected) + render_field_mission_details(db, selected)
                if not panel_contents:
                    panel_contents = '<div class="detail muted">저장된 미션 이력이 없습니다.</div>'

        field_summary = next(iter(fields.values()))
        checkpoint_at = field_summary.ble_checkpoint_at
        checkpoint_error = field_summary.ble_checkpoint_error
        checkpoint_error_label = CHECKPOINT_ERRORS.get(checkpoint_error, "체크포인트 확인 필요")
        if checkpoint_error is not None:
            checkpoint_note = (
                f"현장 BLE 판정 보류 · {checkpoint_error_label} · 기존 기록 보존 · "
                "Direct/Mobile 및 미션 완료 자료는 별도 표시"
            )
        else:
            checkpoint_note = (
                f"현장 BLE 체크포인트 {display_time(checkpoint_at)} KST · 이후 관측은 다음 갱신 때 반영"
                if checkpoint_at is not None else "현장 BLE 체크포인트 생성 전 · 보존 원본 재생"
            )
        navigation = dict(query, panel=active_panel)
        if active_panel == "reasons" and rh_days:
            navigation["rh_days"] = rh_days
        sensor_query = navigation if selected else query
        listed: list[SensorListRow] = []
        all_states: list[str] = []
        high_count = 0
        selected_detail = ""
        for sensor_id, status in direct.items():
            field = fields[sensor_id]
            map_direct = map_direct_display(map_snapshot, sensor_id, now, status)
            assessment = evaluate_sensor(sensor_id, status, field, quality)
            quality_reasons = assessment.quality_reasons
            missing = [item.label for item in assessment.missing]
            state, level = assessment.state, assessment.need
            all_states.append(state)
            if level == "HIGH":
                high_count += 1
            labels = [display_reason(reason) for reason in (status.reported_reason, field.ble_reason, field.ble_data_reason) if reason]
            if status.absence_since is not None:
                duration = threshold_label(int(status.reported_age.total_seconds()))
                labels[0] += f" · 확인 범위 {duration} · {display_time(status.coverage_end_at)} KST까지"
            labels += [escape(reason_label(scope, reason.code)) for scope, reason in quality_reasons]
            empty_label = "현재 확인된 Research 활성 사유 없음" if field.ble_checkpoint_error else "확인된 활성 사유 없음"
            findings = render_findings(labels, empty_label)
            ble_note = '<small class="warning">현장 BLE 판정 보류</small>' if field.ble_checkpoint_error else ""
            pending_note = ""
            if state == "PENDING":
                paths = dict.fromkeys(mode_label(item.mode) for item in assessment.missing if item.mode)
                if paths:
                    pending_note = f'<small>{escape(" · ".join(paths))} 근거 부족</small>'
            ble_observed = ("판정 보류" if field.ble_checkpoint_error
                            else display_time(field.last_ble_observed_at))
            direct_sync = (
                display_reason(status.unavailable_reason or "HISTORY_NOT_CHECKED")
                if not status.latest_available
                else "유효 측정 확인" if status.window_has_measurement else "조회 완료 · 해당 구간 유효 이력 없음"
            )
            last_completed = display_time(field.last_completed_at, "미확인")
            gap_label = display_gap(field.field_gap_ms)
            if selected == sensor_id:
                if active_panel == "overview":
                    panel_contents = render_overview(
                        status, direct_sync, ble_observed, last_completed, gap_label, findings, missing, map_direct,
                    )
                elif active_panel == "measurements":
                    panel_contents = (
                        '<section class="detail"><h3>Direct 수집 상태</h3><dl>'
                        f'<dt>최근 조회 결과</dt><dd>{direct_sync}</dd>'
                        f'<dt>마지막 Direct 수집 완료</dt><dd>{display_time(status.checked_at)}</dd>'
                        f'<dt>최신 Direct 수집 실패</dt><dd>{display_time(status.failed_at, "기록 없음")}</dd>'
                        '</dl></section>' + panel_contents
                    )
                elif active_panel == "field":
                    panel_contents = render_field_summary(
                        field, checkpoint_note, ble_observed, last_completed, gap_label,
                    ) + panel_contents
                selected_detail = render_detail(
                    sensor_id, state, level, query, active_panel, panel_contents,
                )
            active_reasons = frozenset(
                code for code in (status.reported_reason, field.ble_reason, field.ble_data_reason,
                                  *(item.code for _, item in quality_reasons)) if code
            )
            sync_class = "warning" if not status.latest_available and status.last_direct_at else "muted"
            row = SensorListRow(
                sensor_id, state, level, active_reasons, status, field.field_gap_ms,
                f'<tr><th scope="row"><a href="{admin_link(sensor_query, sensor_id)}">{sensor_id}</a></th>'
                f'<td><span class="state {state.lower()}">{STATE_NAMES[state]}</span></td>'
                f"<td>{LEVEL_NAMES[level]}</td>"
                f'<td><span class="compact-label" aria-hidden="true">활성 사유</span>{findings}{ble_note}{pending_note}</td>'
                '<td><span class="compact-label" aria-hidden="true">Direct 측정</span>'
                f'<strong>{escape(map_direct[0])}</strong><small>Map · {escape(map_direct[1])}</small>'
                f'<small class="{sync_class}">History · {cell_time(status.last_direct_at)} · {direct_sync}</small></td>'
                '<td><span class="compact-label" aria-hidden="true">최근 적격 BLE 관측</span>'
                f'{ble_observed if field.ble_checkpoint_error else cell_time(field.last_ble_observed_at)}</td>'
                '<td><span class="compact-label" aria-hidden="true">마지막 미션 최종 완료</span>'
                f'{cell_time(field.last_completed_at)}<small>현장 공백: {gap_label}</small></td></tr>',
                map_direct=map_direct,
                reason_summary=" · ".join(unescape(label) for label in labels) or (
                    "근거 부족 · " + ", ".join(missing) if state == "PENDING" and missing else empty_label
                ),
            )

            if matches_filters(row, **filters):
                listed.append(row)

        ordered = sort_rows(listed, sort)
        selection_controls = (
            f'<input type="hidden" name="sensor" value="{escape(selected, quote=True)}">'
            f'<input type="hidden" name="panel" value="{active_panel}">'
            + (f'<input type="hidden" name="rh_days" value="{rh_days}">' if rh_days else "")
            if selected else ""
        )
        rows = "\n".join(row.html for row in ordered) or '<tr><td class="empty" colspan="7">조건에 맞는 센서가 없습니다.</td></tr>'
        last_map_success = map_snapshot["last_success_at"]
        map_status = {"NOT_CHECKED": "조회 대기", "IN_FLIGHT": "조회 중",
                      "SUCCESS": "조회 완료", "FAILED": "조회 실패"}[map_snapshot["status"]]
        map_note = f"연구실 최신 Direct (Map) · {map_status}"
        if last_map_success:
            map_note += f" · 마지막 조회 성공 {display_time(datetime.fromisoformat(last_map_success))} KST"
        latest_coverage = max((s.coverage_end_at for s in direct.values() if s.coverage_end_at), default=None)
        history_note = f"Direct History · 조회 완료 범위 {display_time(latest_coverage)}"
        if latest_coverage is not None:
            history_note += " KST까지"
        delayed = sum(s.unavailable_reason == "HISTORY_SYNC_DELAYED" for s in direct.values())
        if delayed:
            history_note += f" · 조회 지연 {delayed}대"
        return HTMLResponse(
            template.substitute(
                logout=(
                    '<form method="post" action="/admin/logout"><button>로그아웃</button>'
                    f'<input type="hidden" name="csrfToken" value="{escape(_, quote=True)}"></form>'
                    if isinstance(_, str) else ""
                ),
                page_class="with-detail" if selected else "overview-page",
                high_link=render_high_link(high_count),
                attention_count=sum(state in ("INSPECTION_CANDIDATE", "CAUTION") for state in all_states),
                state_stats=render_state_stats(all_states),
                board=render_board(listed, sensor_query, selected),
                campus_map=render_campus_map(ordered, map_snapshot, navigation if selected else query, selected),
                pager=render_pager(ordered, selected, navigation),
                applied=render_applied(dict(navigation, sensor=selected) if selected else query),
                state_counts=render_state_counts(listed),
                checkpoint_class="warning" if checkpoint_error is not None else "muted",
                evaluated_at=display_time(now), ble_checkpoint_note=escape(checkpoint_note), rows=rows,
                map_note=escape(map_note), history_note=escape(history_note),
                need_options=options_html(NEED_OPTIONS, query["need"]),
                state_options=options_html(STATE_OPTIONS, query["state"]),
                reason_options=options_html(REASON_OPTIONS, query["reason"]),
                direct_sync_options=options_html(DIRECT_SYNC_OPTIONS, query["direct_sync"]),
                gap_options=options_html(GAP_OPTIONS, query["gap"]),
                sort_options=options_html(SORT_OPTIONS, sort), selection_controls=selection_controls,
                result_count=str(len(listed)), total_count=str(len(direct)), detail=selected_detail,
            ),
            headers={
                "Cache-Control": "no-store",
                "Content-Security-Policy": f"default-src 'none'; script-src 'sha256-{SCRIPT_HASH}'; "
                                           "style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'",
                "Referrer-Policy": "strict-origin-when-cross-origin",
                "X-Content-Type-Options": "nosniff",
            },
        )

    return router
