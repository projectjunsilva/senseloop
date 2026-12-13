from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from enum import Enum

from analysis_policy import SETTINGS

DIRECT_ABSENCE_SECONDS = 36 * 3600
DIRECT_ABSENCE_RULE_VERSION = "direct-absence-36h-v1"
DEFAULT_HISTORY_LAG = timedelta(hours=2)


class DirectReason(str, Enum):
    DELAYED = "DIRECT_DELAYED"
    STALE = "DIRECT_STALE"
    LONG_ABSENCE = "DIRECT_LONG_ABSENCE"

    @property
    def threshold_seconds(self):
        return {
            self.DELAYED: SETTINGS.direct_delayed_seconds,
            self.STALE: SETTINGS.direct_stale_seconds,
            self.LONG_ABSENCE: DIRECT_ABSENCE_SECONDS,
        }[self]


@dataclass(frozen=True)
class DirectStatus:
    reason: DirectReason | None
    latest_available: bool
    age: timedelta | None

    @property
    def recheck_need(self) -> str | None:
        if self.reason == DirectReason.STALE:
            return "HIGH"
        if self.reason == DirectReason.DELAYED:
            return "MEDIUM"
        return "LOW" if self.age is not None else None


def evaluate_direct(
    *,
    evaluated_at: datetime,
    last_direct_at: datetime | None,
    latest_available: bool,
    previous_reason: DirectReason | None = None,
) -> DirectStatus:
    """전처리를 통과한 최신 Direct 측정 시각으로 Direct 사유를 계산한다."""
    if evaluated_at.utcoffset() is None:
        raise ValueError("evaluated_at에 시간대가 필요합니다.")

    if not latest_available or last_direct_at is None:
        return DirectStatus(previous_reason, latest_available, None)

    if last_direct_at.utcoffset() is None:
        raise ValueError("last_direct_at에 시간대가 필요합니다.")

    elapsed = (
        evaluated_at.astimezone(timezone.utc)
        - last_direct_at.astimezone(timezone.utc)
    )
    age = max(timedelta(0), elapsed)

    if age >= timedelta(seconds=SETTINGS.direct_stale_seconds):
        reason = DirectReason.STALE
    elif age >= timedelta(seconds=SETTINGS.direct_delayed_seconds):
        reason = DirectReason.DELAYED
    else:
        reason = None

    return DirectStatus(reason, latest_available, age)
