"""Independently reconcile the primary research ledger against local OKX inputs.

Run with python3 -B quant-research/audit.py .data/fund/results.
No strategy imports, orders, network calls, credentials or output files.
An accounting match does not certify exchange fills or allow trading.
"""
import argparse
import csv
from datetime import datetime, timedelta, timezone
import hashlib
import json
import math
from pathlib import Path
import statistics
from zoneinfo import ZoneInfo

HOME = Path(__file__).resolve().parent
CACHE = HOME.parent / '.data'
DUBLIN = ZoneInfo('Europe/Dublin')
MINUTE = 60_000
DAY = 1440 * MINUTE
SYMBOLS = ('BTC-USDT-SWAP', 'ETH-USDT-SWAP')


def check(ok, message):
    if not ok:
        raise ValueError(message)


def equal(actual, expected, what):
    check(math.isfinite(actual) and math.isclose(actual, expected, rel_tol=1e-10, abs_tol=1e-9),
          f'{what}: {actual} != {expected}')


def ms(stamp):
    dt = datetime.fromisoformat(stamp)
    check(dt.utcoffset() == timedelta(0) and not dt.microsecond, f'invalid UTC time {stamp}')
    return int(dt.timestamp()) * 1000


def local_date(t):
    return datetime.fromtimestamp(t / 1000, timezone.utc).astimezone(DUBLIN).date()


def csv_rows(path):
    with path.open(newline='') as f:
        reader = csv.DictReader(f)
        names = reader.fieldnames or []
        check(len(names) == len(set(names)), 'duplicate CSV column')
        return list(reader)


def input_cache(report, trades, step):
    """Store only bars covered by a position. Confirm the entire raw files by hash."""
    hashes = {v['path']: v['sha256'] for v in report['inputs'] if 'path' in v}
    source = CACHE / 'fund-scout'
    rates = {}
    path = source / 'funding.csv'
    check(hashlib.sha256(path.read_bytes()).hexdigest() == hashes[path.name], 'funding checksum')
    for row in csv_rows(path):
        t = int(row['timestamp_ms'])
        key = row['symbol'], t - t % step
        check(key not in rates, 'duplicate funding bar')
        rates[key] = float(row['rate'])

    bars = {}
    for symbol in SYMBOLS:
        wanted = set()
        for row in trades:
            if row['symbol'] != symbol:
                continue
            start, end = ms(row['entry']), ms(row['exit'])
            check(0 <= end - start <= MINUTE * 60, 'invalid trade duration')
            wanted.update(range(start, end + 1, step))
        digest = hashlib.sha256()
        if step == MINUTE:
            path = source / (symbol + '.csv')
            with path.open('rb') as f:
                digest.update(next(f))
                for raw in f:
                    digest.update(raw)
                    t = int(raw[:13])
                    if t in wanted:
                        bars[symbol, t] = tuple(map(float, raw.split(b',')[1:5]))
            expected = hashes[path.name]
        else:
            meta = next(v for v in report['inputs'] if v.get('symbol') == symbol and v['bar'] == '5m')
            pages = range(ms(meta['endExclusive']), ms(meta['start']), -300 * step)
            for until in reversed(pages):
                content = (CACHE / 'fund' / symbol / '5m' / f'{until}.json').read_bytes()
                digest.update(content)
                if not wanted.isdisjoint(range(until - 300*step, until, step)):
                    for row in json.loads(content)['data']:
                        t = int(row[0])
                        if t in wanted and row[8] == '1':
                            bars[symbol, t] = tuple(map(float, row[1:5]))
            expected = meta['sha256']
        check(digest.hexdigest() == expected, f'{symbol} checksum')
    return bars, rates


def cap(rule, basis, ceiling):
    amount, percent = rule.get('amount'), rule.get('percent')
    check(amount is not None or percent is not None, 'unspecified limit')
    check(amount is None or 0 < amount < 1e12, 'invalid amount')
    check(percent is None or 0 < percent <= 100, 'invalid percentage')
    return min(amount if amount is not None else math.inf,
               basis * min(percent if percent is not None else ceiling, ceiling) / 100)


def spot_prices(report, symbol, step):
    """Stream historical spot opens and closes in UTC, checking the source digest."""
    digest = hashlib.sha256()
    first = ms(report['start'])
    if step == MINUTE:
        path = CACHE / 'fund-scout' / (symbol + '.csv')
        expected = next(x['sha256'] for x in report['inputs'] if x.get('path') == path.name)
        with path.open('rb') as f:
            digest.update(next(f))
            for line in f:
                digest.update(line)
                ts = int(line[:13])
                if ts >= first:
                    fields = line.split(b',')
                    yield ts, float(fields[1]), float(fields[4])
    else:
        meta = next(x for x in report['inputs'] if x.get('symbol') == symbol and x['bar'] == '1Dutc')
        for until in reversed(range(ms(meta['endExclusive']), ms(meta['start']), -300*DAY)):
            raw = (CACHE / 'fund' / symbol / '1Dutc' / f'{until}.json').read_bytes()
            digest.update(raw)
            for row in reversed(json.loads(raw)['data']):
                if int(row[0]) >= first and row[8] == '1':
                    yield int(row[0]), float(row[1]), float(row[4])
        expected = meta['sha256']
    check(digest.hexdigest() == expected, f'{symbol} checksum')


def check_benchmark(report):
    """Rebuild buy-and-hold from spot data independently of the strategy ledger."""
    first, end = ms(report['start']), ms(report['endExclusive'])
    step = report['benchmarkMarkMinutes'] * MINUTE
    check(step in (DAY, MINUTE), 'benchmark interval')
    fee = report['feesPerSide']['spot']
    slip = report['slippagePerSide']['spot']
    equal(fee, .001, 'spot fee')
    equal(slip, .0005, 'spot slippage')
    btc = spot_prices(report, 'BTC-USDT', step)
    eth = spot_prices(report, 'ETH-USDT', step)
    prior = peak = 1.
    worst = 0.
    returns = []
    for t, (bt, bo, bc), (et, eo, ec) in zip(range(first, end, step), btc, eth, strict=True):
        check(t == bt == et and min(bc, ec) > 0, 'spot series mismatch')
        if t == first:
            allocation = .5 / ((1+slip)*(1+fee))
            btc_size, eth_size = allocation/bo, allocation/eo
        nav = btc_size*bc + eth_size*ec
        if t + step == end:
            nav *= (1-slip)*(1-fee)
        peak = max(peak, nav)
        worst = max(worst, 1-nav/peak)
        if (t+step) % DAY == 0:
            returns.append(nav/prior-1)
            prior = nav
    benchmark = report['metrics'][0]['benchmark']
    equal(benchmark['returnPct'], 100*(prior-1), 'benchmark net return')
    equal(benchmark['sharpe'], statistics.mean(returns)*math.sqrt(365)/statistics.stdev(returns),
          'benchmark Sharpe')
    equal(benchmark['drawdownPct'], 100*worst, 'benchmark drawdown')


def reconcile(report, trades, daily, bars, rates):
    cfg = report['config']
    check(report['mode'] == 'OFFLINE_RESEARCH' and report['status'] == 'BLOCKED'
          and report['ordersEnabled'] is False and report['reasons'], 'trading lock missing')
    check(1 <= cfg['minLeverage'] <= cfg['maxLeverage'] <= 100, 'leverage range')
    first, end = ms(report['start']), ms(report['endExclusive'])
    step = report['barMinutes'] * MINUTE
    base = ms(next(x['start'] for x in report['inputs'] if x.get('bar') == '5m'))
    check(first % DAY == end % DAY == 0 and end-first == DAY*len(daily), 'daily gaps')
    check(len(report['folds']) >= 60 and len(daily) >= 365*5, 'incomplete exam period')
    check(report['benchmarkMarkMinutes'] == (1 if step == MINUTE else 1440), 'unequal sampling')
    equity = peak = opening = initial = float(cfg['capital'])
    check(0 < initial < 1e12 and len(daily) >= 2, 'invalid starting equity or period')
    specs = json.loads((HOME / 'instruments.json').read_text())
    fee_rate = report['feesPerSide']['swap']
    equal(fee_rate, .0005, 'fee rate')
    closed_days = {}
    prev_exit, day = first - 1, None
    worst = 0.
    locks = []
    actual_overruns = 0

    for n, r in enumerate(trades, 1):
        t, u = ms(r['entry']), ms(r['exit'])
        sym, tag = r['symbol'], r['regime']
        label = f'#{n} {sym} {r["entry"]}'
        check(sym in SYMBOLS and tag in ('nervous', 'calm', 'ranging'), label + ' policy')
        check(first <= t <= u < end and t > prev_exit, label + ' overlap or time outside test')
        check(t % (5*MINUTE) == u % step == 0 and t // (5*MINUTE) > prev_exit // (5*MINUTE),
              label + ' candle alignment')
        check(t == base + int(r['entryIndex'])*step and u == base + int(r['exitIndex'])*step,
              label + ' source index')
        check(u-t == int(r['minutes'])*MINUTE <= (30 if tag == 'nervous' else 60)*MINUTE,
              label + ' duration')
        check(5 <= t // MINUTE % 480 < 420, label + ' funding exclusion')
        prev_exit = u
        if day != local_date(t):
            day, opening = local_date(t), equity
        check(day == local_date(u), label + ' crossed risk day')
        check(not locks or (locks[-1][1] == 'DAY' and local_date(locks[-1][0]) < day),
              label + ' submitted while locked')

        d = {'long': 1, 'short': -1}[r['side']]
        entry, exit_price, stop, qty, loss = (float(r[k]) for k in
            ('entryEstimate', 'exitEstimate', 'stop', 'units', 'plannedLoss'))
        spec = specs[sym]
        lots = qty / (float(spec['lotSz']) * float(spec['ctVal']))
        lev = int(r['leverage'])
        check(qty > 0 and min(entry, stop, exit_price) > 0 and d*(entry-stop) > 0,
              label + ' invalid size or stop')
        equal(lots, round(lots), label + ' lot step')
        check(qty >= float(spec['ctVal'])*float(spec['minSz']) and
              cfg['minLeverage'] <= lev <= cfg['maxLeverage'], label + ' size or leverage')
        equal(float(r['equityBefore']), equity, label + ' opening equity')
        slip = report['slippagePerSide'][sym]
        equal(slip, .0001 if sym.startswith('BTC') else .0005, label + ' slippage')
        equal(entry, bars[sym, t][0]*(1+d*slip), label + ' entry')
        reference = exit_price / (1-d*slip)
        op, high, low, close = bars[sym, u]
        check(low-1e-8 <= reference <= high+1e-8, label + ' exit outside candle')
        if r['reason'] in ('free_fall', 'trend_reversal', 'equity_brake', 'timeout'):
            equal(reference, op, label + ' exit open')
        if r['reason'] == 'window_end':
            equal(reference, close, label + ' terminal close')
        check(r['reason'] in ('free_fall', 'trend_reversal', 'equity_brake', 'timeout',
                              'window_end', 'target', 'stop'), label + ' unknown exit reason')
        planned_cost = entry*fee_rate + stop*(fee_rate+slip+slip*fee_rate) + entry*slip/(1-slip)
        equal(loss, qty*(abs(entry-stop)+planned_cost), label + ' planned loss')
        fraction = .5 if tag == 'nervous' else 1.
        day_floor = opening - cap(cfg['daily'], opening, 3)
        peak_floor = peak - cap(cfg['drawdown'], peak, 15)
        check(0 < loss < .01*equity*fraction and
              loss <= fraction*min(200, cap(cfg['trade'], equity, 1))+1e-10 and
              equity-loss/fraction > max(day_floor, peak_floor), label + ' risk exceeded')
        check(qty*entry <= equity*min(.9*lev, fraction, .9*cfg['maxLeverage']*fraction)+1e-9
              and (abs(entry-stop)/entry+.01)*lev < 1, label + ' margin')
        fee = (entry+exit_price)*fee_rate*qty
        equal(float(r['fee']), fee, label + ' fees')
        funding = 0.
        for mark_time in range(t, u+1, step):
            op, _, _, close = bars[sym, mark_time]
            if mark_time > t and (sym, mark_time) in rates:
                funding += qty*d*op*rates[sym, mark_time]
            if mark_time == u:
                pnl = (exit_price-entry)*d*qty - fee - funding
                value = equity + pnl
            else:
                value = equity + (close-entry)*d*qty - entry*qty*fee_rate - funding
            peak = max(peak, value)
            worst = max(worst, 1 - value/peak)
            if value <= peak-cap(cfg['drawdown'],peak,15) or value <= day_floor:
                reason = 'DRAWDOWN' if value <= peak-cap(cfg['drawdown'],peak,15) else 'DAY'
                at = mark_time if mark_time == u else mark_time+step
                check(at == u, label + ' delayed brake')
                if locks and locks[-1][0] == u:
                    if reason == 'DRAWDOWN':
                        locks[-1] = (at, reason)
                else:
                    locks.append((at, reason))
        equal(float(r['funding']), funding, label + ' funding')
        equal(float(r['net']), pnl, label + ' net')
        actual_overruns += pnl < -loss-1e-9
        equity = value
        equal(float(r['equityAfter']), equity, label + ' final equity')
        closed_days[(u//DAY+1)*DAY] = equity

    check(locks == [(ms(x['at']), x['reason']) for x in report['brakes']], 'brake mismatch')
    nav = {first: initial}
    daily_peak, daily_worst = initial, 0.
    returns = []
    for i, row in enumerate(daily, 1):
        t = first + i*DAY
        check(ms(row['endUtcExclusive']) == t, 'daily date mismatch')
        nav[t] = closed_days.get(t, nav[t-DAY])
        equal(float(row['researchEquity']), nav[t], row['endUtcExclusive'] + ' NAV')
        daily_peak = max(daily_peak, nav[t])
        daily_worst = max(daily_worst, 1-nav[t]/daily_peak)
        returns.append(nav[t]/nav[t-DAY]-1)
    stdev = statistics.stdev(returns)
    sharpe = statistics.mean(returns)*math.sqrt(365)/stdev if stdev > 1e-12 else None
    primary = report['metrics'][0]['strategy']
    for summary in (primary, report['strategyPath']):
        check(summary['trades'] == len(trades), 'trade count')
        equal(summary['returnPct'], 100*(equity/initial-1), 'net return')
        if sharpe is None:
            check(summary['sharpe'] is None, 'constant NAV')
        else:
            equal(summary['sharpe'], sharpe, 'daily Sharpe')
    equal(report['strategyPath']['drawdownPct'], 100*worst, 'path drawdown')
    equal(primary['drawdownPct'], 100*(daily_worst if report['benchmarkMarkMinutes'] == 1440 else worst),
          'comparison drawdown')
    next_start = first
    for fold in report['folds']:
        a, b = ms(fold['testStart']), ms(fold['testEndExclusive'])
        check(base <= ms(fold['trainingStart']) < a == next_start < b, 'split discontinuity')
        check(28*DAY <= b-a <= 31*DAY, 'invalid monthly test window')
        scores = {int(key): score for key, score in fold['trainingScores'].items()}
        check(set(scores) == {10, 12, 16} and all(math.isfinite(v) for v in scores.values()),
              'invalid training scores')
        check(scores[fold['lookback']] == max(scores.values()), 'training selection mismatch')
        equal(fold['returnPct'], 100*(nav[b]/nav[a]-1), 'monthly return')
        check(fold['trades'] == sum(a <= ms(x['entry']) < b for x in trades), 'monthly trades')
        next_start = b
    check(next_start == end, 'missing last window')
    check(set(report['regimes']) == {'calm', 'ranging', 'nervous', 'free_fall'}, 'regime coverage')
    if 'inactiveMonths' in report:
        check(report['inactiveMonths'] == sum(not f['trades'] for f in report['folds']), 'inactive months')
    if 'lastExit' in report:
        check(report['lastExit'] == (trades[-1]['exit'] if trades else None), 'last exit')
    for label, group in report['regimes'].items():
        relevant = [x for x in trades if x['regime'] == label]
        check(group['trades'] == len(relevant), label + ' count')
        for target, key in [('net','net'),('fees','fee'),('funding','funding')]:
            equal(group[target], math.fsum(float(x[key]) for x in relevant), label + ' ' + target)
    return dict(audit='RECONCILED', mode=report['mode'], ordersEnabled=False, trades=len(trades),
                startEquity=initial, endEquity=equity, net=equity-initial,
                fees=math.fsum(float(x['fee']) for x in trades),
                funding=math.fsum(float(x['funding']) for x in trades),
                days=len(daily), sharpe=sharpe, pathDrawdownPct=worst*100,
                lossesAbovePlan=actual_overruns, locks=len(locks))


def audit(folder):
    report = json.loads((folder/'report.json').read_text())
    trades = csv_rows(folder/'trades.csv')
    daily = csv_rows(folder/'equity.csv')
    check(report['barMinutes'] in (1,5), 'bar interval')
    bars, rates = input_cache(report, trades, report['barMinutes']*MINUTE)
    summary = reconcile(report, trades, daily, bars, rates)
    check_benchmark(report)
    summary['benchmark'] = 'RECONCILED'
    return summary


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path)
    try:
        print(json.dumps(audit(parser.parse_args().folder), indent=2, allow_nan=False))
    except (OSError, ValueError, KeyError, TypeError, IndexError, ArithmeticError, csv.Error) as exc:
        raise SystemExit(f'AUDIT FAILED: {exc}')
