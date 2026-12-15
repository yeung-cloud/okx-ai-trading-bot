"""No network. No process secrets. Only injected stubs and temporary storage."""
from datetime import datetime, timedelta
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE)]
from delivery import process, telegram


class TestDelivery(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.out = Path(temp.name)
        self.when = datetime.fromisoformat('2026-12-14T08:01:00+00:00')
        self.now = lambda: self.when
        self.status = dict(ordersEnabled=False, trading='LOCKED', status='OBSERVATION',
                           asOf=self.when.isoformat(), expiresAt='2026-12-14T09:00:00+00:00',
                           summary='行情摘要', sourceMode='PUBLIC')
        self.send = Mock(return_value=('SENT', 0))
        for name in ('night', 'morning'):
            (self.out/f'2026-12-14-{name}.md').write_text('untrusted report content')

    def test_default_off_and_no_retroactive_delivery(self):
        with patch('http.client.HTTPSConnection.request', side_effect=AssertionError) as request:
            self.assertEqual(process(self.out, self.status, self.now), {'LOCAL_ONLY': 2})
            process(self.out, self.status, self.now, self.send)
            self.send.assert_not_called()
            request.assert_not_called()

    def test_restart_dedup_and_restricted_text(self):
        for _ in range(2):
            self.assertEqual(process(self.out, self.status, self.now, self.send), {'SENT': 2})
        self.assertEqual(self.send.call_count, 2)
        self.assertNotIn('untrusted', str(self.send.call_args_list))
        self.assertIn('行情摘要', str(self.send.call_args_list))

    def test_rate_limit_resume(self):
        self.send.side_effect = [('RETRY', 120), ('SENT', 0), ('SENT', 0)]
        process(self.out, self.status, self.now, self.send)
        self.when += timedelta(seconds=100)
        process(self.out, self.status, self.now, self.send)
        self.assertEqual(self.send.call_count, 1)
        self.when += timedelta(seconds=20)
        self.assertEqual(process(self.out, self.status, self.now, self.send), {'SENT': 2})

    def test_unknown_ack_and_crash_do_not_resend(self):
        self.send.side_effect = [TimeoutError(), ('SENT', 0)]
        process(self.out, self.status, self.now, self.send)
        db = sqlite3.connect(self.out/'delivery.sqlite')
        with db:
            db.execute("UPDATE queue SET state='SENDING' WHERE state='SENT'")
        db.close()
        self.assertEqual(process(self.out, self.status, self.now, self.send), {'UNKNOWN': 2})
        self.assertEqual(self.send.call_count, 2)

    def test_expired_blocks_only_one_notice(self):
        self.when += timedelta(hours=1)
        for _ in range(2):
            self.assertEqual(process(self.out, self.status, self.now, self.send), {'SENT': 1})
        self.send.assert_called_once()
        self.assertNotIn('行情摘要', str(self.send.call_args))

    def test_no_cross_day_retry(self):
        self.send.return_value = ('UNCONFIGURED', 60)
        process(self.out, self.status, self.now, self.send)
        self.when += timedelta(days=1)
        self.status.update(asOf=self.when.isoformat(),expiresAt=(self.when+timedelta(minutes=5)).isoformat())
        self.assertEqual(process(self.out, self.status, self.now, self.send), {'EXPIRED': 2})
        self.assertEqual(self.send.call_count, 1)

    def test_skipped_day_recorded_without_backdating(self):
        process(self.out, self.status, self.now)
        self.when += timedelta(days=2)
        self.status.update(asOf=self.when.isoformat(), expiresAt=(self.when+timedelta(minutes=5)).isoformat())
        counts = process(self.out, self.status, self.now, self.send)
        self.assertEqual(counts, {'LOCAL_ONLY': 2, 'MISSED': 2})
        self.send.assert_not_called()

    def test_stops_retrying_after_rate_limit_cap(self):
        self.send.return_value = ('RETRY', 60)
        (self.out/'2026-12-14-morning.md').unlink()
        for _ in range(7):
            counts = process(self.out, self.status, self.now, self.send)
            self.when += timedelta(seconds=61)
        self.assertEqual(counts, {'EXHAUSTED': 1})
        self.assertEqual(self.send.call_count, 5)

    def test_invalid_authority_state_has_no_sender(self):
        self.status['ordersEnabled'] = True
        with self.assertRaises(ValueError):
            process(self.out, self.status, self.now, self.send)
        self.send.assert_not_called()

    def test_mocked_bot_private_receipt_and_no_secret_echo(self):
        lookup = {'FUND_OBSERVER_BOT_TOKEN':'1:test_only', 'FUND_OBSERVER_CHAT_ID':'123'}.get
        connect = Mock()
        response = connect.return_value.getresponse.return_value
        response.status = 200
        response.read.return_value = json.dumps({'ok':True,'result':{'chat':{'type':'private','id':123},'message_id':5}})
        self.assertEqual(telegram('local test',lookup=lookup,connect=connect), ('SENT',0))
        response.status = 429
        response.read.return_value = '{"ok":false,"parameters":{"retry_after":78}}'
        self.assertEqual(telegram('local test',lookup=lookup,connect=connect), ('RETRY',78))
        connect.side_effect = TimeoutError('must not leak')
        self.assertEqual(telegram('local test',lookup=lookup,connect=connect), ('UNKNOWN',0))

    def test_offline_files_cannot_trigger_external_notices(self):
        self.status['sourceMode'] = 'FILE'
        with self.assertRaises(ValueError):
            process(self.out, self.status, self.now, self.send)
        self.send.assert_not_called()


if __name__ == '__main__':
    unittest.main()
