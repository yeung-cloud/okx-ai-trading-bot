"""Immutable snapshot of a candle stream and its independently timed events."""
from collections.abc import Iterable, Mapping
from dataclasses import dataclass, replace
from datetime import datetime, timedelta
from math import isfinite
from types import MappingProxyType

from .clock import as_utc


@dataclass(frozen=True, slots=True)
class Candle:
    open_time: datetime
    bar_width: timedelta
    open: float
    high: float
    low: float
    close: float
    volume: float
    confirmed: bool = True

    def __post_init__(self):
        object.__setattr__(self, "open_time", as_utc(self.open_time))
        if self.bar_width <= timedelta(0):
            raise ValueError("bar_width must be positive")
        if type(self.confirmed) is not bool:
            raise TypeError("confirmed must be a boolean")
        for name in ("open", "high", "low", "close", "volume"):
            value = float(getattr(self, name))
            if not isfinite(value):
                raise ValueError(f"Invalid {name}")
            object.__setattr__(self, name, value)
        if (self.low <= 0 or self.volume < 0 or self.low > min(self.open, self.close)
                or self.high < max(self.open, self.close)):
            raise ValueError("Invalid OHLCV")


def _freeze(value):
    if isinstance(value, Mapping):
        if any(type(key) is not str for key in value):
            raise TypeError("Event keys must be strings")
        return MappingProxyType({key: _freeze(item) for key, item in value.items()})
    if isinstance(value, (tuple, list)):
        return tuple(_freeze(item) for item in value)
    if value is None or type(value) in (bool, int, float, str):
        return value
    raise TypeError("Use JSON-compatible event values")


@dataclass(frozen=True, slots=True)
class Event:
    visible_at: datetime
    payload: Mapping[str, object]

    def __post_init__(self):
        object.__setattr__(self, "visible_at", as_utc(self.visible_at))
        object.__setattr__(self, "payload", _freeze(self.payload))


@dataclass(frozen=True, slots=True, init=False)
class PointInTimeView:
    as_of: datetime
    closed: tuple[Candle, ...]
    events: tuple[Event, ...]

    def __init__(self, as_of: datetime, candles: Iterable[Candle] = (), events: Iterable[Event] = ()):
        cutoff = as_utc(as_of)
        closed = (replace(c) for c in candles if c.confirmed and c.open_time + c.bar_width <= cutoff)
        visible = (replace(e) for e in events if e.visible_at < cutoff)
        object.__setattr__(self, "as_of", cutoff)
        object.__setattr__(self, "closed", tuple(sorted(closed, key=lambda c: c.open_time)))
        object.__setattr__(self, "events", tuple(sorted(visible, key=lambda e: e.visible_at)))
