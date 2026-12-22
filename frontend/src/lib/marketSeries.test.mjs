import { test } from 'node:test';
import assert from 'node:assert/strict';
import { normalizeBars, trendEndpoints, markerBucket, precision } from './marketSeries.ts';

const at = Date.UTC(2026, 11, 22, 9, 0);
const row = (n = 0) => ({ ts: at + n * 60000, o: 10 + n, h: 12 + n, l: 9 + n, c: 11 + n, vol: 3 });

test('normalization rejects invalid OHLC, deduplicates a revision, and never invents a missing minute', () => {
  const data = normalizeBars([row(3), row(0), { ...row(), vol: 4 }, { ...row(1), l: 14 },
    { ...row(2), vol: -1 }, { ...row(5), c: NaN }, { ...row(), ts: 0 }]);
  assert.deepEqual(data.map(r => [r.ts, r.vol]), [[at, 4], [at + 180000, 3]]);
  assert.equal(precision([row()]), 2);
  assert.equal(precision([{...row(),o:Number('93848.35379733335'),h:95000,l:92000,c:93000}]),3);
  assert.equal(precision([{ ...row(), l: 0.00000311 }]), 8);
});

test('replay events are anchored only to a present bar', () => {
  const data = [row(0), row(2)];
  assert.equal(markerBucket(data, at + 23000), at);
  assert.equal(markerBucket(data, at - 3000), null);
  assert.equal(markerBucket(data, at + 60000), null);
  assert.equal(markerBucket(data, at + 120000), at + 120000);
  assert.equal(markerBucket(data, at + 180000), null);
});

test('trend line retains least-squares endpoint behavior', () => {
  assert.deepEqual(trendEndpoints([row(0), row(1), row(2)]), [11, 13]);
  assert.equal(trendEndpoints([row()]), null);
});
