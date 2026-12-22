import { test } from 'node:test';
import assert from 'node:assert/strict';
import { buckets, clockTime, phaseEntries, phaseNames, selectedTraces, slipGap, timeline } from './latency.ts';

test('book, tier and mark share a single measured stage after checking all conditional orders', () => {
  const phases = timeline({ risk_quote: 52, risk_algo_wall: 92, risk_algo_3: 40, api: 146, risk_wallet: 7 });
  assert.equal(phaseNames.risk_quote, '盘口、风险档位与标记价');
  assert.equal(phases.longest, 'risk_quote');
  assert.deepEqual(phases.steps, [['risk_wallet', 7], ['risk_algo_3', 40], ['risk_quote', 52]]);
  assert.equal(phaseNames.risk_prices, '风险档位与标记价');
});

test('the slowest measured step ignores overlapping totals, parallel research and missing values', () => {
  const result = timeline({
    ack: 8.5, database: null, first_fill: 21, risk_local: 0, trigger_submit: 29,
    signal_submit: 26, ai_research: 700, final_fill: 40, risk_total: 12,
    shadow_compute: 600, api: -1, queue_wait: 5, commit: Infinity, trigger_evaluation: 18, protection: 90,
  });
  assert.deepEqual(result.steps, [['queue_wait', 5], ['risk_local', 0], ['ack', 8.5]]);
  assert.equal(result.longest, 'ack');
  assert.deepEqual(result.other.map(([key]) => key).sort(), [
    'ai_research', 'final_fill', 'first_fill', 'protection', 'risk_total', 'shadow_compute',
    'signal_submit', 'trigger_evaluation', 'trigger_submit',
  ]);
  assert.equal(timeline({ ack: null, final_fill: 300 }).longest, undefined);
  assert.equal(timeline({ ack: 0 }).longest, 'ack');
});

test('unknown measurements remain visible but cannot masquerade as an execution step', () => {
  assert.deepEqual(timeline({ new_total: 888, ack: 6 }).other, [['new_total', 888]]);
  assert.deepEqual(phaseEntries({ extra: 2, ack: 8, queue_wait: 3 }), [['queue_wait', 3], ['ack', 8], ['extra', 2]]);
});

test('latency buckets preserve zeros and the open upper tail without fabricating missing observations', () => {
  const rows = buckets([0, 2, 0, 0, 0, 0, 0, 0, 0, 1]);
  assert.deepEqual(rows[0], { label: '≤1', count: 0 });
  assert.deepEqual(rows[1], { label: '1–5', count: 2 });
  assert.deepEqual(rows.at(-1), { label: '>1000', count: 1 });
  assert.deepEqual(buckets([1, 2]), []);
  assert.deepEqual(buckets([0, 0, 0, 0, 0, 0, 0, 0, 0, null]), []);
  assert.deepEqual(buckets(Array(10).fill(0)), []);
});

test('millisecond timestamps are UTC; missing and invalid values do not become the epoch', () => {
  assert.equal(clockTime('2026-12-19T00:00:00.007981+09:00'), '2026-12-18 15:00:00.007');
  assert.equal(clockTime('1970-01-01T00:00:00Z'), '1970-01-01 00:00:00.000');
  for (const value of [null, undefined, '', 'invalid']) assert.equal(clockTime(value), '—');
});

test('slippage gap compares a pair within one trace and preserves a favourable negative result', () => {
  assert.equal(slipGap(1, -0.75), -1.75);
  assert.equal(slipGap(0, 0), 0);
  assert.equal(slipGap(null, 2), null);
  assert.equal(slipGap(1.5, NaN), null);
});

test('replay can only show exact decision matches for the active venue, including every matching request', () => {
  const rows = [
    { signalId: 's2', venue: 'DEMO', decisionId: 'X' }, { signalId: 's1', venue: 'LIVE', decisionId: 'X' },
    { signalId: 's3', venue: 'DEMO', decisionId: 'XY' }, { signalId: 's4', venue: 'DEMO', decisionId: 'X' },
  ];
  assert.deepEqual(selectedTraces({ traces: rows, venue: 'DEMO' }, 'X'), [rows[0], rows[3]]);
  assert.deepEqual(selectedTraces({ traces: rows, venue: 'DEMO' }), [rows[0], rows[2], rows[3]]);
  assert.deepEqual(selectedTraces({ traces: rows, venue: 'DEMO' }, ''), []);
});

test('separate algorithm order batches, waits and checks from overlapping risk, request and research totals', () => {
  const result = timeline({
    risk_algo_wall: 160, risk_algo_1: 50, risk_algo_2: 70, risk_algo_3: 40,
    risk_precompute: 97, api: 244, selection: 3, risk_ledger: 7, rate_limit_wait: 35,
    risk_equity: 30, risk_positions: 25, clock_wait: 2, risk_intent: 1,
  });
  assert.equal(result.longest, 'risk_algo_2');
  assert.deepEqual(Object.fromEntries(result.other), {api: 244, risk_algo_wall: 160, risk_precompute: 97});
  assert.equal(result.steps.length, 10);
});

test('latest execution metrics ignore another venue, simulations, later observations and missing submissions', async () => {
  const {latestSubmission} = await import('./latency.ts');
  const entry = (source, at, venue='DEMO') => ({source, venue, timestamps: {orderSubmittedAt: at}});
  const expected = entry('DEMO', '2026-12-18T15:00:10.000Z');
  const later = '2026-12-18T15:00:13.000Z';
  const other = [entry('DEMO', 'unknown'), entry('SIMULATED', later),entry('LIVE', later),entry('DEMO',later,'LIVE'),
    entry('UNKNOWN',later),entry('DEMO', undefined)];
  assert.equal(latestSubmission({venue: 'DEMO', traces:other}), undefined);
  assert.equal(latestSubmission({venue:'DEMO',traces:[...other,entry('DEMO','2026-12-18T15:00:07.000Z'), expected]}), expected);
});

test('unverified exchange time never participates in the local sequence or invents a timer market stamp', async () => {
  const { eventTimes } = await import('./latency.ts');
  const labels = { exchangeEventAt: 'event', localReceivedAt: 'local', orderSubmittedAt: 'sent', firstFillAt: 'fill' };
  const timestamps = { exchangeEventAt: '2026-02-01T02:01:00Z', localReceivedAt: '2026-02-01T02:00:00Z',
    orderSubmittedAt: '2026-02-01T02:00:01Z', firstFillAt: '2026-02-01T02:01:02Z' };
  const trace = { timestamps, cause: 'BOOK' };
  const names = rows => rows.map(([key]) => key);
  for (const clock of [{}, { clockOffsetMs: 60_100 }, { clockOffsetMs: 60_100, clockUncertaintyMs: -1 }]) {
    const { points, uncalibrated } = eventTimes(labels, { ...trace, ...clock });
    assert.deepEqual(names(points), ['localReceivedAt', 'orderSubmittedAt']);
    assert.deepEqual(names(uncalibrated), ['exchangeEventAt', 'firstFillAt']);
  }
  const details = eventTimes(labels, { ...trace, clockOffsetMs: 60_100, clockUncertaintyMs: 20 });
  assert.deepEqual(names(details.points), Object.keys(labels));
  assert.deepEqual(details.uncalibrated, []);
  for (const cause of ['TIMER', 'CANDLE']) {
    assert.deepEqual(names(eventTimes(labels, { ...trace, cause }).uncalibrated), ['firstFillAt']);
  }
});

test('order-flow and calibration measurements cannot be counted as trading steps', () => {
  const research = { flow_update: 15, flow_queue_wait: 18, flow_publish: 53, shadow_training: 402, shadow_record: 39 };
  for (const key of Object.keys(research)) assert.match(phaseNames[key], /[\u4e00-\u9fff]/);
  const phases = timeline({ ...research, strategy: 1.2 });
  assert.deepEqual(phases.steps, [['strategy', 1.2]]);
  assert.equal(phases.longest, 'strategy');
  assert.equal(phaseEntries({ ...research, unknown: 1 }).length, 6);
});

test('direction prefetch and public read breakdown cannot inflate the slowest strategy step', () => {
  const prefetch = { direction_warm: 228, direction_read: 26 };
  for (const key of Object.keys(prefetch)) assert.match(phaseNames[key], /[\u4e00-\u9fff]/);
  const result = timeline({ ...prefetch, strategy: 2 });
  assert.deepEqual(result.steps, [['strategy', 2]]);
  assert.equal(result.longest, 'strategy');
});
