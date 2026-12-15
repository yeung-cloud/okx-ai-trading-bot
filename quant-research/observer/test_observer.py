"""Offline scheduling tests. A cached OKX observation supplies all tested prices."""
from datetime import datetime, timedelta
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock

HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent), str(HERE)]
from feed import ROOT
from watcher import Observer, checked, due, publish


class ScheduleTests(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.out = Path(folder.name)

    def slots(self, iso):
        return [p.name for _, _, p in due(datetime.fromisoformat(iso + '+00:00'), self.out)]

    def test_winter_and_restart(self):
        self.assertEqual(self.slots('2026-12-14T01:59:59'), [])
        self.assertEqual(self.slots('2026-12-14T02:00'), ['2026-12-14-night.md'])
        self.assertEqual(self.slots('2026-12-14T08:00'), ['2026-12-14-night.md', '2026-12-14-morning.md'])
        for _, _, path in due(datetime.fromisoformat('2026-12-14T09:00+00:00'), self.out):
            self.assertTrue(publish(path, 'first', replace=False))
            self.assertFalse(publish(path, 'second', replace=False))
            self.assertEqual(path.read_text(), 'first')
        self.assertEqual(self.slots('2026-12-14T23:59'), [])
        self.assertEqual(self.slots('2026-12-15T00:30'), [])

    def test_dublin_spring_and_fall_transitions(self):
        # Spring skips 01:00 local. Autumn repeats it before 02:00.
        self.assertEqual(self.slots('2026-03-29T00:59'), [])
        self.assertEqual(self.slots('2026-03-29T01:00'), ['2026-03-29-night.md'])
        self.assertEqual(self.slots('2026-03-29T07:00')[-1], '2026-03-29-morning.md')
        self.assertEqual(self.slots('2026-10-25T00:30'), [])
        self.assertEqual(self.slots('2026-10-25T01:30'), [])
        self.assertEqual(self.slots('2026-10-25T02:00'), ['2026-10-25-night.md'])

    def test_missing_file_no_network_or_order(self):
        now = datetime.fromisoformat('2026-12-14T02:00+00:00')
        result = Observer(self.out, self.out, lambda: now, file=self.out/'absent').tick()
        self.assertEqual(result['status'], 'BLOCKED')
        self.assertFalse(result['ordersEnabled'])
        self.assertEqual(result['written'], [])


@unittest.skipUnless((ROOT/'current.json').exists(), 'requires a previously cached public snapshot')
class SnapshotTests(unittest.TestCase):
    def setUp(self):
        folder = TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.out = Path(folder.name)
        self.raw = json.loads((ROOT/'current.json').read_text())
        self.when = datetime.fromisoformat(self.raw['asOf'])
        self.expiry = datetime.fromisoformat(self.raw['expiresAt'])
        self.source = Mock(return_value=self.raw)
        self.notes = Mock(return_value=('night', 'morning'))
        self.observer = Observer(self.out, self.out, lambda: self.when, file=None,
                                 live_source=self.source, render=self.notes)

    def test_hourly_cache_and_expiry(self):
        self.raw['summary'] = 'untrusted'
        result = self.observer.tick()
        self.assertEqual(result['status'], 'OBSERVATION')
        self.assertFalse(result['ordersEnabled'])
        self.assertNotIn('untrusted', result['summary'])
        self.assertEqual(self.observer.tick()['written'], [])
        self.source.assert_called_once()
        self.when = self.expiry
        result = self.observer.tick()
        self.assertEqual(result['status'], 'BLOCKED')
        self.assertFalse(result['ordersEnabled'])
        self.assertEqual(self.source.call_count, 2)
        self.assertNotIn('markets', json.loads((self.out/'status.json').read_text()))

    def test_future_time_and_tampered_input(self):
        with self.assertRaises(ValueError):
            checked(self.raw, self.when - timedelta(microseconds=1))
        self.raw['ordersEnabled'] = True
        self.assertEqual(self.observer.tick()['status'], 'BLOCKED')
        self.raw['ordersEnabled'] = False
        self.raw['markets'][0]['closedRows'].pop()
        self.assertEqual(self.observer.tick()['status'], 'BLOCKED')

    def test_cannot_publish_expired_report(self):
        # Force a slot so this clock-boundary test is independent of the cached UTC hour.
        from unittest.mock import patch
        def delayed(*args):
            self.when = self.expiry
            return 'night', 'morning'
        self.notes.side_effect = delayed
        with patch('watcher.due', return_value=[(0, self.when, self.out/'late.md')]):
            self.assertEqual(self.observer.tick()['status'], 'BLOCKED')
        self.assertFalse((self.out/'late.md').exists())


if __name__ == '__main__':
    unittest.main()
