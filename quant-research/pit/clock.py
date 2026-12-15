"""UTC replay time. No wall-clock fallback."""
from datetime import datetime, timezone


def as_utc(value: datetime) -> datetime:
    if value.utcoffset() is None:
        raise ValueError("PIT timestamps must include a UTC offset")
    return value.astimezone(timezone.utc)


class ReplayClock:
    def __init__(self, start: datetime):
        self._now = as_utc(start)

    def now(self) -> datetime:
        return self._now

    def advance_to(self, instant: datetime) -> None:
        instant = as_utc(instant)
        if instant < self._now:
            raise ValueError("Replay cannot move backwards")
        self._now = instant
