"""Optional, one-way research notifications. Nothing in the queue can authorize orders."""
from contextlib import closing
from datetime import date, datetime, timedelta
import http.client
import json
import os
import re
import sqlite3

from review import ZONE
from watcher import SLOTS


def telegram(text, *, lookup=os.getenv, connect=http.client.HTTPSConnection):
    """Only called with explicit opt-in. Never persist URLs, credentials, or error bodies."""
    token = lookup('FUND_OBSERVER_BOT_TOKEN') or ''
    target = lookup('FUND_OBSERVER_CHAT_ID') or ''
    if not re.fullmatch(r'[0-9]+:[A-Za-z0-9_-]+', token) or not re.fullmatch(r'[1-9][0-9]*', target):
        return 'UNCONFIGURED', 60
    try:
        with closing(connect('api.telegram.org', timeout=8)) as client:
            body = json.dumps({'chat_id': target, 'text': text,
                               'link_preview_options': {'is_disabled': True}})
            client.request('POST', '/bot' + token + '/sendMessage', body,
                           {'Content-Type': 'application/json'})
            response = client.getresponse()
            data = json.loads(response.read(65536))
            if response.status == 429 and data.get('ok') is False:
                return 'RETRY', max(60, int(data.get('parameters', {}).get('retry_after', 60)))
            if response.status == 200 and data.get('ok') is True:
                receipt = data['result']
                if (str(receipt['chat']['id']) == target and receipt['chat']['type'] == 'private'
                        and type(receipt['message_id']) is int and receipt['message_id'] > 0):
                    return 'SENT', 0
            if 400 <= response.status < 500 and data.get('ok') is False:
                return 'REJECTED', 0
    except Exception:
        pass
    # The server may have processed a request even if no acknowledgement arrived.
    return 'UNKNOWN', 0


def message(kind, now, status):
    """Only emit fixed research notices and the regenerated market summary, never report text."""
    head = now.astimezone(ZONE).isoformat(timespec='minutes') + ' · 基金研究 · 禁止下单\n'
    if kind == 'blocked':
        return head + '行情或研究账本核验失败。暂停生成报告，等待下次核验。'
    if kind == 'night':
        return head + '夜间复盘已保存至本机。昨日模拟成交、损益和止损执行情况未知。'
    if kind == 'morning':
        return (head + '早报已保存至本机。' + status['summary']
                + '\n昨日模拟成交、净损益和剩余熔断额度未知。无已通过考试的变更。')
    raise ValueError('unsupported notification')


def process(out, status, clock, sender=None):
    """Recover from durable report filenames, including a crash just before enqueue."""
    now = clock()
    local = now.astimezone(ZONE)
    day = local.date()
    end = datetime.combine(day + timedelta(days=1), datetime.min.time(), ZONE)
    if status.get('ordersEnabled') is not False or status.get('trading') != 'LOCKED':
        raise ValueError('research only')
    valid = (status.get('status') == 'OBSERVATION'
             and datetime.fromisoformat(status['asOf']) <= now < datetime.fromisoformat(status['expiresAt']))
    if sender is not None and status.get('sourceMode') != 'PUBLIC':
        raise ValueError('only the public observer may send')
    new = 'PENDING' if sender else 'LOCAL_ONLY'
    with closing(sqlite3.connect(out/'delivery.sqlite', timeout=2)) as db:
        with db:
            db.execute('''CREATE TABLE IF NOT EXISTS queue (
                id TEXT PRIMARY KEY, kind TEXT, state TEXT, expires INTEGER,
                attempts INTEGER DEFAULT 0, retry INTEGER DEFAULT 0)''')
            db.execute('CREATE TABLE IF NOT EXISTS calendar (id INTEGER PRIMARY KEY, last_day TEXT)')
            previous = db.execute('SELECT last_day FROM calendar WHERE id=1').fetchone()
            prior = date.fromisoformat(previous[0]) if previous else day
            if prior > day:
                raise ValueError('clock moved backwards')
            # Do not backdate a missing report with today's observations.
            while prior < day:
                for _, kind in SLOTS:
                    db.execute("INSERT OR IGNORE INTO queue(id,kind,state,expires) VALUES(?,?,?,?)",
                               (f'{prior}-{kind}', kind, 'MISSED', now.timestamp()))
                prior += timedelta(days=1)
            db.execute('INSERT OR REPLACE INTO calendar VALUES(1,?)', (day.isoformat(),))
            # Entrypoint holds an exclusive lock. SENDING can only be from an interrupted run.
            db.execute("UPDATE queue SET state='UNKNOWN' WHERE state='SENDING'")
            db.execute("UPDATE queue SET state='EXPIRED' WHERE state IN ('PENDING','RETRY','UNCONFIGURED') AND expires<=?",
                       (now.timestamp(),))
            if valid:
                db.execute("UPDATE queue SET state='RECOVERED' WHERE kind='blocked' AND state IN ('PENDING','RETRY','UNCONFIGURED')")
                for hour, kind in SLOTS:
                    key = f'{day}-{kind}'
                    if local.hour >= hour and (out/(key+'.md')).is_file():
                        db.execute("INSERT OR IGNORE INTO queue(id,kind,state,expires) VALUES(?,?,?,?)",
                                   (key, kind, new, end.timestamp()))
            else:
                bucket = int(now.timestamp()) // 3600
                db.execute("INSERT OR IGNORE INTO queue(id,kind,state,expires) VALUES(?,?,?,?)",
                           (f'{bucket}-blocked', 'blocked', new, min(end.timestamp(), (bucket+1)*3600)))
        if sender:
            rows = db.execute("""SELECT id,kind,attempts,expires FROM queue
                WHERE state IN ('PENDING','RETRY','UNCONFIGURED') AND retry<=? ORDER BY rowid""",
                              (now.timestamp(),)).fetchall()
            for key, kind, attempts, expiry in rows:
                if (kind == 'blocked') == valid:
                    continue
                current = clock()
                if current < now or current.timestamp() >= expiry or (valid and current >= datetime.fromisoformat(status['expiresAt'])):
                    break
                if db.execute("SELECT MAX(retry) FROM queue").fetchone()[0] > current.timestamp():
                    break
                text = message(kind, current, status)
                with db:
                    db.execute("UPDATE queue SET state='SENDING' WHERE id=?", (key,))
                try:
                    result, delay = sender(text)
                except Exception:
                    result, delay = 'UNKNOWN', 0
                if result != 'UNCONFIGURED':
                    attempts += 1
                if result == 'RETRY' and attempts >= 5:
                    result = 'EXHAUSTED'
                with db:
                    db.execute('UPDATE queue SET state=?,attempts=?,retry=? WHERE id=?',
                               (result, attempts, int(clock().timestamp()) + delay, key))
                if delay:
                    break
        return dict(db.execute('SELECT state,COUNT(*) FROM queue GROUP BY state'))
