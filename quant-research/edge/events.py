"""A decision at i uses prices no later than the close of i-1."""
import numpy as np

from regime import CALM, NERVOUS, RANGING, prior, lag
from rules import combine, first_per_interval


def events(m, spot, days):
    f = m.feature
    _, high, low, price, volume = f.candles.T
    close = lag(price)
    change = close / lag(price, 2) - 1
    hourly = close / lag(price, 13) - 1
    basis = price / spot[:, 3] - 1
    innovation = lag(basis) - lag(prior(basis, 48, 'mean'))
    pressure = np.sign(innovation)
    short_shock = np.abs(change) >= .015
    reversal = (np.abs(hourly) >= .03) & (change * hourly < 0)
    raw = {
        'basis': np.where((np.abs(innovation) >= .001) & (pressure * change < 0), pressure, 0),
        'shock': np.select([short_shock, reversal], [-np.sign(change), -np.sign(hourly)], 0),
        'cascade': np.where((np.abs(innovation) >= .0005) & (pressure * hourly >= .02), pressure, 0)
    }
    i = np.arange(len(days))
    eligible = ((i % 96 > 0) & (i % 96 < 84) & (days == days[np.minimum(i + 12, len(i) - 1)])
                & ~f.blocked & (f.atr > 0) & (lag(volume) > 0) & (lag(spot[:, 4]) > 0))
    radius = 2 * lag(prior(price, 20, 'std'))
    cost = (.0005 + m.slip) * (close + m.mean)
    screened = {}
    for key, side in raw.items():
        touched = np.where(side > 0, lag(low) <= m.mean - radius, lag(high) >= m.mean + radius)
        room = side * (m.mean - close) >= 2 * cost
        allowed = (((f.regime == CALM) & (side == f.trend))
                   | ((f.regime == RANGING) & touched & room) | (f.regime == NERVOUS))
        screened[key] = first_per_interval(np.where(eligible & allowed, side, 0))
    return screened


def signals(markets, spots, days):
    candidates = [events(m, s, days) for m, s in zip(markets, spots, strict=True)]
    return {k: combine([s[k] for s in candidates]) for k in candidates[0]}
