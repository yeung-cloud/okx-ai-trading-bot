"""Restart-safe Dublin scheduling with an immutable local note per slot."""
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
from tempfile import NamedTemporaryFile

import review
import snapshot

UTC = timezone.utc
SLOTS = ((2, 'night'), (8, 'morning'))


def due(now, out):
    local = now.astimezone(review.ZONE)
    for index, (hour, label) in enumerate(SLOTS):
        at = local.replace(hour=hour, minute=0, second=0, microsecond=0, fold=0)
        path = out / f'{local.date()}-{label}.md'
        if local >= at and not path.exists():
            yield index, at, path


def checked(source, now):
    """Trust only current-hour closed rows, never replay a cached summary verbatim."""
    now = now.astimezone(UTC)
    cutoff = now.replace(minute=0, second=0, microsecond=0)
    expiry = cutoff + timedelta(hours=1)
    if (source['status'] != 'OBSERVATION' or source['ordersEnabled'] is not False
            or source['clockSource'] != snapshot.CLOCK
            or datetime.fromisoformat(source['cutoff']) != cutoff
            or datetime.fromisoformat(source['expiresAt']) != expiry
            or not cutoff <= datetime.fromisoformat(source['asOf']) <= now):
        raise ValueError('stale or invalid snapshot')
    markets = source['markets']
    if [m['symbol'] for m in markets] != list(snapshot.SWAPS):
        raise ValueError('incomplete market set')
    summaries = [snapshot.measure(m['symbol'], m['closedRows'], int(cutoff.timestamp()) * 1000)
                 for m in markets]
    return dict(status='OBSERVATION', ordersEnabled=False, cutoff=cutoff.isoformat(),
                asOf=source['asOf'], expiresAt=expiry.isoformat(), clockSource=snapshot.CLOCK,
                sources=[m['source'] for m in summaries],
                summary=cutoff.isoformat() + ' ' + '，'.join(m['reason'] for m in summaries))


def publish(path, text, *, replace):
    # Link only complete files, without overwriting another run's completed slot.
    with NamedTemporaryFile('w', dir=path.parent, encoding='utf-8', delete=False) as stream:
        tmp = Path(stream.name)
        try:
            stream.write(text)
            stream.flush()
            os.fsync(stream.fileno())
            if replace:
                tmp.replace(path)
            else:
                try:
                    os.link(tmp, path)
                except FileExistsError:
                    return False
            return True
        finally:
            tmp.unlink(missing_ok=True)


class Observer:
    def __init__(self, results, out, clock, *, file, live_source=None, render=review.summary):
        self.results = results
        self.out = out
        self.clock = clock
        self.file = file
        self.live_source = live_source
        self.render = render
        self.cache = None

    def read(self):
        if self.live_source is None:
            return json.loads(self.file.read_text(encoding='utf-8'))
        # A validated public window is immutable for the remainder of its hour.
        if self.cache is None or self.clock() >= datetime.fromisoformat(self.cache['expiresAt']):
            self.cache = self.live_source()
        return self.cache

    def tick(self):
        written = []
        status_file = self.out / 'status.json'
        try:
            source = self.read()
            now = self.clock()
            status = checked(source, now)
            slots = list(due(now, self.out))
            if slots:
                with NamedTemporaryFile('w', dir=self.out, encoding='utf-8') as temp:
                    json.dump(status, temp, ensure_ascii=False)
                    temp.flush()
                    notes = self.render(self.results, Path(temp.name), now)
                # Independent auditing may take long enough to cross an hour or day.
                completed = self.clock()
                if completed < now or completed >= datetime.fromisoformat(status['expiresAt']):
                    raise ValueError('expired during audit')
                for index, at, path in slots:
                    stamp = completed.astimezone(review.ZONE).isoformat(timespec='seconds')
                    timing = '补记' if completed - at >= timedelta(minutes=1) else '生成'
                    header = (f'> 计划 {at.isoformat(timespec="minutes")} · {timing} {stamp} · '
                              '仅本地观察，禁止下单。行情截至生成时最近一根已收盘小时线。\n\n')
                    if publish(path, header + notes[index], replace=False):
                        written.append(path.name)
        except Exception as exc:
            # Retain no stale success after a failed refresh or an invalid research ledger.
            self.cache = None
            status = dict(status='BLOCKED', ordersEnabled=False, error=type(exc).__name__,
                          summary='公开行情或历史账本未核实，暂停生成报告，禁止下单。')
        status.update(checkedAt=self.clock().astimezone(UTC).isoformat(), written=written,
                      trading='LOCKED', sourceMode='PUBLIC' if self.live_source else 'FILE')
        publish(status_file, json.dumps(status, ensure_ascii=False, allow_nan=False, indent=2) + '\n',
                replace=True)
        return status
