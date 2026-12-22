import test from 'node:test';
import assert from 'node:assert/strict';
import { isLabReport } from './quantLab.ts';

import { report } from '../../tests/labFixture.mjs';
const [baseline] = report.groups;

test('offline lab never accepts execution, promotion, duplicate groups or a changed frozen denominator', () => {
  assert.ok(isLabReport(report));
  for (const patch of [{ordersEnabled:true}, {autoPromote:true}, {groups:[baseline,baseline]}, {status:'OK'}])
    assert.equal(isLabReport({...report,...patch}), false);
  const changed = structuredClone(report);
  changed.groups[0].fixed.rolling.locked++;
  assert.equal(isLabReport(changed), false);
});

test('do not display malformed market slices, conflicting reconciliation or unsupported coverage', () => {
  for (const change of [v=>v.audit.reproduction.rolling.mismatches++,
    v=>v.groups[0].fixed.rolling.byRegime.trend.bySide.long.correct15=8,
    v=>v.groups[0].portfolio.rolling.fees=Infinity, v=>v.groups[1].coverage.available=8,
    v=>v.groups[0].name={html:'unknown'}, v=>v.reasons=[null]]) {
    const invalid = structuredClone(report);
    change(invalid);
    assert.equal(isLabReport(invalid),false);
  }
});

test('match each baseline portfolio to its audit and require unique ablation ids', () => {
  for (const k of ['rolling','stress','recent']) {
    const changed = structuredClone(report);
    changed.groups[0].portfolio[k] = {...changed.groups[0].portfolio[k],trades:5};
    assert.equal(isLabReport(changed), false, k);
  }
  const copy = {...baseline,id:'B-minus-price'};
  assert.equal(isLabReport({...report,ablations:[copy]}), true);
  assert.equal(isLabReport({...report,ablations:[copy,copy]}), false);
  assert.equal(isLabReport({...report,ablations:[baseline]}), false);
});


test('training, validation and held-out fixed opportunities partition the same population', () => {
  for (const change of [
    g=>g.fixed.training=g.fixed.rolling,
    g=>g.fixed.recent.changed=1,
    g=>{g.fixed.recent.flat30=0;g.fixed.recent.missing30++},
    g=>g.fixed.recent.gained30=1,
    g=>g.fixed.recent.correct30=2,
  ]) {
    const changed = structuredClone(report);
    change(changed.groups[0]);
    assert.equal(isLabReport(changed),false);
  }
  const varied = {...structuredClone(baseline),id:'B-minus-volume'};
  varied.fixed.recent.flat30--;
  varied.fixed.recent.missing30++;
  assert.equal(isLabReport({...report,ablations:[varied]}),false);
});


test('fixed comparisons keep the same regimes and original directions even when totals agree', () => {
  const changed = structuredClone(report);
  const r = changed.groups[0].fixed.rolling.byRegime.trend;
  r.bySide = {short:r.bySide.long};
  assert.equal(isLabReport(changed),false);
  for (const change of [
    r=>{r.byOriginalSide={short:r.byOriginalSide.long};r.bySide={short:r.bySide.long}},
    r=>{r.bySide={short:r.bySide.long}},
    r=>{r.bySide={typo:r.bySide.long}},
    (_r,p)=>p.byRegime={range:p.byRegime.trend},
  ]) {
    const b = {...structuredClone(baseline),id:'B-test'};
    const p = b.fixed.recent;
    change(p.byRegime.trend,p);
    assert.equal(isLabReport({...report,ablations:[b]}),false);
  }
});

test('a real change from long to short keeps the original direction for comparison', () => {
  const b = {...structuredClone(baseline),id:'B-test'};
  const p = b.fixed.recent, r = p.byRegime.trend;
  for (const s of [p,r,r.byOriginalSide.long]) Object.assign(s,{changed:4,gained30:1,lost30:1});
  r.bySide = {short:{...r.byOriginalSide.long}};
  assert.equal(isLabReport({...report,ablations:[b]}),true);
  r.bySide.short.changed--;
  assert.equal(isLabReport({...report,ablations:[b]}),false);
});
