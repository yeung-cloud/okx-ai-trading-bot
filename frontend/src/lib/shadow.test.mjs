import test from 'node:test';
import assert from 'node:assert/strict';
import { detailedReport, flow, live, offline, btc, row } from '../../tests/shadowFixture.mjs';
import { aiStatus, flowQuality, isOfflineShadow, isShadowView, availableComparison, probability, summaryMeans, modelSource } from './shadow.ts';

test('shadow reports are display-only and reject inconsistent counts and fabricated AI history',()=>{
  assert.equal(isOfflineShadow(offline),true);
  for (const corrupt of [
    r=>r.autoPromote=true,r=>r.ordersEnabled=true,r=>r.mode='LIVE',r=>r.schema='shadow-replay/v1',
    r=>r.sourceSha256='unverified',r=>r.opportunities--,r=>r.byGroup[btc].total++,
    r=>r.byGroup.ALL.scored++,r=>r.byGroup.RANGE.paired++,r=>delete r.byGroup.EXTREME,
    r=>r.byGroup.TREND.ece=2,r=>r.byGroup.ALL.brier=Infinity,r=>r.summary.aiScored++,
    r=>r.summary.aiMeanBps=0,r=>r.summary.paired++,r=>r.portfolio.weights[btc]='unknown',
  ]) {
    const r=structuredClone(offline);
    corrupt(r);
    assert.equal(isOfflineShadow(r),false,String(corrupt));
  }
});

test('fixed opportunities, same-side groups, non-flat samples, funding and holdout cannot silently drift',()=>{
  assert.equal(isOfflineShadow(detailedReport()),true);
  for (const corrupt of [
    r=>delete r.horizons,r=>r.primaryMinutes=15,r=>r.baseline.retainedOpportunities--,
    r=>r.baseline.signedHorizonPairs[60].matched--,r=>r.baseline.risk.after='c'.repeat(64),
    r=>r.baseline.accounts.rolling.afterSha256='c'.repeat(64),r=>r.baseline.accounts.stress.scale=1,
    r=>r.byGroup.ALL.sideOnly.deltaMeanBps=99,r=>r.horizons[30].byGroup.ALL.nonFlat.long--,
    r=>r.horizons[15].byGroup.ALL.flat++,r=>r.horizons[60].byGroup.TREND.unknownFunding++,
    r=>r.horizons[15].byGroup[btc].noSettlementScenario.scored--,
    r=>r.horizons[60].byGroup.SHORT=structuredClone(r.byGroup.LONG),
    r=>r.horizons[15].byGroup.PROTECTED.sideOnly.changed++,r=>r.horizons[30].byPeriod.outOfSample.sideOnly.samples--,
    r=>delete r.horizons[30].byPeriod.outOfSample,r=>r.periods.validation.endExclusive=r.periods.recent.endExclusive,
    r=>r.availability.observedFlow=true,r=>r.summary.rejected++,
  ]) {
    const report=detailedReport();
    corrupt(report);
    assert.equal(isOfflineShadow(report),false,String(corrupt));
  }
});

test('AI can be counted only when valid, directional and generated in the first minute',()=>{
  const status=(changes,at=live.asOf)=>aiStatus({...row,ai:{...row.ai,...changes}},at);
  assert.equal(status({}),'VALID');
  assert.equal(status({generatedAt:'2026-01-06T10:01:12Z'}),'VALID');
  assert.equal(status({generatedAt:'2026-01-06T10:01:12.000000001Z'}),'LATE');
  assert.equal(status({generatedAt:'2026-01-06T10:00:11.999999999Z'}),'INVALID');
  assert.equal(status({},row.asOf),'FUTURE');
  assert.equal(status({direction:'UNAVAILABLE'}),'INVALID');
  assert.equal(status({direction:'NEUTRAL'}),'ABSTAIN');
  assert.equal(status({direction:'FLAT'}),'VALID');
  assert.equal(status({status:'FAILED'}),'FAILED');
});

test('a forecast generated late or trained through the signal is not an online prediction',()=>{
  assert.equal(modelSource(row,live.asOf),'ONLINE');
  assert.equal(modelSource({...row,generatedAt:'2026-01-06T10:01:12.000000001Z'},live.asOf),'RETROSPECTIVE');
  assert.equal(modelSource({...row,source:'RETROSPECTIVE'},live.asOf),'RETROSPECTIVE');
  assert.equal(modelSource({...row,forecast:{...row.forecast,trainedThrough:row.asOf}},live.asOf),'UNAVAILABLE');
  assert.equal(modelSource({...row,forecast:null},live.asOf),'UNAVAILABLE');
  assert.equal(modelSource(row,row.asOf),'UNAVAILABLE');
});

test('visibly separate modeled or missing evidence and reject mismatched venue or unsafe responses',()=>{
  assert.equal(isShadowView(live,'DEMO'),true);
  assert.equal(isShadowView(live,'LIVE'),false);
  assert.equal(isShadowView({...live,ordersEnabled:true}),false);
  assert.equal(isShadowView({...live,version:'v1'}),false);
  assert.equal(isShadowView({...live,markets:[{...flow(),venue:'LIVE'}]}),false);
  assert.equal(isShadowView({...live,rows:[{...row,flow:flow('OTHER-USDT-SWAP')}]}),false);
  assert.equal(isShadowView({...live,rows:[{...row,asOf:'2027-01-01T00:00:00Z'}]}),false);
});

test('snapshot quality uses its own observation and receipt cutoff and keeps zero probability',()=>{
  const f=flow();
  assert.equal(flowQuality(f,'books5'),'OK');
  f.quality.normalizedOfi='ZERO_ACTIVITY';
  assert.equal(flowQuality(f,'normalizedOfi'),'ZERO_ACTIVITY');
  assert.equal(flowQuality(f,'multiOfi'),'OK');
  f.observedTimes.books5='2026-01-06T10:00:11.000000001Z';
  assert.equal(flowQuality(f,'books5'),'CLOCK_SKEW');
  f.observedTimes.books5='2026-01-06T10:00:10Z';
  f.quality.trades='STALE';
  assert.equal(flowQuality(f,'trades'),'STALE');
  f.receivedTimes.books5='2026-01-06T10:00:12.001Z';
  assert.equal(flowQuality(f,'books5'),'FUTURE');
  assert.equal(flowQuality(f,'ofiZ'),'FUTURE');
  assert.equal(flowQuality(f,'ofi'),'FUTURE');
  f.receivedTimes.books5='2026-01-06T10:00:12.000000001Z';
  assert.equal(flowQuality(f,'books5'),'FUTURE');
  f.receivedTimes.books5='2026-01-06T10:00:12Z';
  assert.equal(flowQuality(f,'books5'),'FUTURE');
  f.observedTimes['open-interest']='2026-01-06T10:00:13Z';
  assert.equal(flowQuality(f,'open-interest'),'FUTURE');
  delete f.quality.ofiZ;
  assert.equal(flowQuality(f,'ofiZ'),'MISSING');
  assert.equal(probability(0),0);
  assert.equal(probability(null),null);
  assert.equal(probability(2),null);
});

test('premature outcomes and unpaired three-way means cannot masquerade as zero',()=>{
  const [settled,,pending]=row.comparisons;
  assert.equal(availableComparison(settled,live.asOf),true);
  assert.equal(availableComparison(settled,live.asOf,row.asOf),true);
  assert.equal(availableComparison({...settled,status:'CONFLICT'},live.asOf,row.asOf),false);
  assert.equal(availableComparison({...settled,availableAt:'2026-01-06T10:15:11.999999999Z'},live.asOf,row.asOf),false);
  assert.equal(availableComparison(pending,live.asOf),false);
  assert.equal(availableComparison({...settled,availableAt:'2026-01-06T10:45:01Z'},live.asOf),false);
  assert.equal(availableComparison({...settled,availableAt:null},live.asOf),false);
  assert.deepEqual(summaryMeans(live.summary),[7,7,-33]);
  assert.deepEqual(summaryMeans({...live.summary,paired:0}),[null,null,null]);
  assert.deepEqual(summaryMeans({...live.summary,aiMeanBps:null}),[null,null,null]);
});
