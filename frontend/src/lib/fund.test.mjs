// node --experimental-strip-types --test src/lib/fund.test.mjs
import assert from 'node:assert/strict';
import test from 'node:test';
import { isReport, limits, previewLimit, toDraft, validate } from './fund.ts';

const config = {
  version: 7, capital: 1000, minLeverage: 1, maxLeverage: 20,
  trade: { amount: null, percent: 0.5 },
  daily: { amount: 20, percent: 3 },
  drawdown: { amount: 125, percent: null },
};

test('save and export preserve version, dual limits and omitted fields', () => {
  const draft = toDraft(config);
  assert.deepEqual(validate(draft, config.version), config);
  draft.capital = '0.00000001';
  assert.equal(validate(draft, 7).capital, 1e-8);
  assert.equal(toDraft(validate(draft, 7)).capital, draft.capital);
});

test('the tighter amount wins on either side of the crossover', () => {
  const draft = toDraft(config);
  assert.deepEqual(limits.map(rule => previewLimit(draft, rule).value), [5, 20, 125]);
  draft.capital = '500';
  assert.deepEqual(limits.map(rule => previewLimit(draft, rule).value), [2.5, 15, 75]);
});

test('fixed-only inputs still respect percentage and personal ceilings', () => {
  const draft = toDraft(config);
  for (const { key } of limits) draft[key] = { amount: '1000', percent: '' };
  assert.deepEqual(limits.map(rule => previewLimit(draft, rule).value), [10, 30, 150]);
  assert.equal(previewLimit(draft, limits[0]).strict, true);
  draft.capital = '25000';
  assert.deepEqual(previewLimit(draft, limits[0]), { value: 200, strict: false });
});

test('invalid numeric inputs cannot be saved as null or rounded silently', () => {
  const draft = toDraft(config);
  const invalid = patch => assert.equal(typeof validate({ ...draft, ...patch }, 7), 'string');
  for (const capital of ['', '0', '-1', '1e2', 'Infinity', '0.000000001', '999999999999.99999999']) invalid({ capital });
  for (const minLeverage of ['0', '1.5', '21']) invalid({ minLeverage });
  invalid({ maxLeverage: '101' });
  for (const percent of ['', '0', '101', 'NaN']) invalid({ daily: { percent, amount: '' } });
  invalid({ trade: { amount: '0', percent: '0.5' } });
});

test('display-only reports reject malformed series and missing benchmark data', () => {
  const report = { status: 'BLOCKED', reasons: ['UNVERIFIED'], metrics: [] };
  assert.equal(isReport(report), true);
  assert.equal(isReport({ ...report, reasons: [null] }), false);
  const stats = { returnPct: 0, sharpe: null, drawdownPct: 0 };
  const item = { period: 'fixture', strategy: { ...stats, trades: 0 } };
  assert.equal(isReport({ ...report, metrics: [item] }), false);
  assert.equal(isReport({ ...report, metrics: [{ ...item, benchmark: stats }] }), true);
  assert.equal(isReport({ ...report, metrics: [{ ...item, benchmark: { ...stats, sharpe: Infinity } }] }), false);
});
