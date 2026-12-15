"""Read-only, hourly OKX snapshot. No quote in this file authorizes an order."""
import argparse
import json
from pathlib import Path
from tempfile import NamedTemporaryFile
import time

import numpy as np
import requests

from feed import BAR, ROOT, SWAPS, iso
from regime import NAMES, UNKNOWN, classify

CLOCK = 'https://www.okx.com/api/v5/public/time'
CANDLES = 'https://www.okx.com/api/v5/market/candles'
HOUR = BAR['1H']
AGE_MS = 5_000
LABELS = ('未确认', '平稳', '震荡', '紧张', '急跌')


def checked_hours(rows, cutoff):
    """Only completed candles. Expired, ambiguous and inconsistent windows are rejected."""
    if cutoff % HOUR or not isinstance(rows, list) or not 88 <= len(rows) <= 300:
        raise ValueError('invalid hourly window')
    candles = []
    seen = set()
    for row in rows:
        if not isinstance(row, list) or len(row) != 9 or row[8] not in ('0', '1'):
            raise ValueError('invalid candle schema')
        ts = int(row[0])
        if ts in seen or ts % HOUR or ts > cutoff:
            raise ValueError('duplicate, misaligned or future candle')
        seen.add(ts)
        if ts == cutoff and row[8] == '0':
            continue  # the forming candle is excluded before reading any price
        if ts >= cutoff or row[8] != '1':
            raise ValueError('unexpected confirmation flag')
        candles.append(row)
    candles.sort(key=lambda x: int(x[0]))
    if len(candles) < 88 or any(
            int(row[0]) != cutoff - (len(candles) - i) * HOUR for i, row in enumerate(candles)):
        raise ValueError('missing hour or stale window')
    data = np.array([r[1:6] for r in candles], dtype=float)
    o, high, low, close, volume = data.T
    if (not np.isfinite(data).all() or (low <= 0).any() or (volume < 0).any()
            or (high < np.maximum(o, close)).any() or (low > np.minimum(o, close)).any()):
        raise ValueError('invalid OHLCV')
    return candles, data


def measure(symbol, rows, cutoff):
    candles, data = checked_hours(rows, cutoff)
    # classify(t) reads only prices strictly before t. Reserve a price-less
    # row to request the state at cutoff instead of lagging by one more hour.
    tags, blocked, raw, ret, ratio, er = classify(np.vstack([data, np.full((1, 5), np.nan)]))
    active, candidate = int(tags[-1]), int(raw[-1])
    if UNKNOWN in (active, candidate) or not np.isfinite([ret[-1], ratio[-1], er[-1]]).all():
        raise ValueError('no confirmed state or incomplete indicators')
    streak = 0
    for value in raw[::-1]:
        if value != candidate:
            break
        streak += 1
    status = (f'候选{LABELS[candidate]} {streak}/3' if candidate != active
              else f'连续 {streak} 根{LABELS[candidate]}')
    reason = (f'{symbol.split("-")[0]} {LABELS[active]}（6 小时 {ret[-1]:+.2%}，'
              f'振幅 {ratio[-1]:.2f} 倍，方向效率 {er[-1]:.3f}，{status}'
              + ('，状态禁开' if blocked[-1] else '') + '）')
    return dict(symbol=symbol, confirmed=NAMES[active], candidate=NAMES[candidate],
                streak=streak, blockedByRegime=bool(blocked[-1]), return6h=float(ret[-1]),
                amplitudeRatio=float(ratio[-1]), efficiency12h=float(er[-1]), reason=reason,
                count=len(candles), lastClosedOpen=iso(int(candles[-1][0])),
                source=f'{CANDLES}?instId={symbol}&bar=1H&limit=300',
                closedRows=candles)


def clock(hour_start, server_ms, local_ms, elapsed_ms):
    if not (0 <= elapsed_ms <= AGE_MS and abs(local_ms-server_ms) <= AGE_MS):
        raise ValueError('stale clock or slow collection')
    if server_ms // HOUR * HOUR != hour_start or local_ms // HOUR * HOUR != hour_start:
        raise ValueError('different hour boundaries')


def _public(session, url, **params):
    response = session.get(url, params=params, timeout=(3, 4), allow_redirects=False)
    response.raise_for_status()
    data = response.json()
    if response.status_code != 200 or data.get('code') != '0' or not data.get('data'):
        raise ValueError('missing public data')
    return data['data']


def snapshot():
    start = time.monotonic()
    with requests.Session() as session:
        before = int(_public(session, CLOCK)[0]['ts'])
        cutoff = before // HOUR * HOUR
        clock(cutoff, before, int(time.time()*1000), (time.monotonic()-start)*1000)
        results = [measure(s, _public(session, CANDLES, instId=s, bar='1H', limit=300), cutoff)
                   for s in SWAPS]
        after = int(_public(session, CLOCK)[0]['ts'])
    clock(cutoff, after, int(time.time()*1000), (time.monotonic()-start)*1000)
    if not 0 <= after-before <= AGE_MS:
        raise ValueError('exchange time discontinuity')
    return dict(status='OBSERVATION', ordersEnabled=False, clockSource=CLOCK,
                asOf=iso(after), cutoff=iso(cutoff), expiresAt=iso(cutoff+HOUR),
                summary=iso(cutoff) + ' ' + '，'.join(x['reason'] for x in results),
                markets=results)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=ROOT / 'current.json')
    path = parser.parse_args().output
    try:
        result = snapshot()
    except (requests.RequestException, ValueError, TypeError, KeyError, IndexError, OverflowError) as e:
        # Replace any prior snapshot so a failed refresh cannot leave a stale success.
        result = dict(status='BLOCKED', ordersEnabled=False, asOf=iso(time.time()*1000),
                      summary='公开行情核验失败，停止分类', error=type(e).__name__)
    path.parent.mkdir(parents=True, exist_ok=True)
    body = json.dumps(result, ensure_ascii=False, allow_nan=False)
    with NamedTemporaryFile('w', dir=path.parent, encoding='utf-8', delete=False) as f:
        f.write(body + '\n')
    Path(f.name).replace(path)
    print(result['summary'])
    return 0 if result['status']=='OBSERVATION' else 1


if __name__ == '__main__':
    raise SystemExit(main())
