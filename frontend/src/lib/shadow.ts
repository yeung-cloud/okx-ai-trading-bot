// Measurements are never defaulted to zero. Rates are fractions, amounts are in contracts.
export type Measure = number | null;
type Timestamp = string | null;
type Level = { price: Measure; size: Measure };
export const feeds = ['books5','trades','open-interest','funding-rate','ofi','normalizedOfi','multiOfi','cvd','ofiZ','cvdZ'] as const;
export type Feed = typeof feeds[number];
export type Flow = {
  symbol:string; venue:string; status:string; asOf:string; observedAt:Timestamp; receivedAt:Timestamp;
  ofi:Measure; normalizedOfi:Measure; multiOfi:Measure; cvd:Measure; ofiZ:Measure; cvdZ:Measure;
  spreadBps:Measure; fundingRate:Measure; nextFundingAt:Timestamp; bids:Level[]; asks:Level[]; alerts:string[];
  bidDepth:Measure; askDepth:Measure; depthChangePct:Measure; priceChangePct:Measure;
  openInterest:Measure; openInterestChangePct:Measure; bookSamples:Measure; tradeSamples:Measure;
  quality:Record<string,string>; observedTimes:Record<string,Timestamp>; receivedTimes:Record<string,Timestamp>;
};
type Distribution = { pUp:Measure; pDown:Measure; pFlat:Measure };
type Interval = { low:Measure; high:Measure };
type Bin = {index:number; samples:number; predicted:Measure; observed:Measure};
export type Forecast = {
  raw:Distribution|null; calibrated:Distribution|null; samples:number; meanUpBps:Measure; meanDownBps:Measure;
  group:string; trainedThrough:Timestamp; reliability:Bin[]; brier:Measure; ece:Measure;
  upInterval:Interval|null; downInterval:Interval|null; missing:string[];
};
type Fill = {status:string; requested:Measure; filled:Measure; averagePrice:Measure; impactBps:Measure; levels:Measure};
type Side = {side:string; grossEvBps:Measure; feesBps:Measure; spreadBps:Measure; impactBps:Measure;
  latencyBps:Measure; fundingBps:Measure; totalCostBps:Measure; netEvBps:Measure; winBps:Measure; lossBps:Measure; kelly:Measure};
export type Edge = {
  direction:string; source:'BOOK'|'MODELED'|'NONE'; buy:Fill|null; sell:Fill|null; longSide:Side|null; shortSide:Side|null;
  stress:{scenario:string;longNetEvBps:Measure;shortNetEvBps:Measure;direction:string}[]; missing:string[];
};
export type Comparison = {
  minutes:number; status:string; availableAt:Timestamp; moveBps:Measure; longBps:Measure; shortBps:Measure;
  flatBps:Measure; programBps:Measure; mathBps:Measure; aiBps:Measure;
};
export type ShadowRow = {
  eventId:number; decisionId:string; symbol:string; stage:string; programSide:string; regime:string;
  asOf:string; generatedAt:Timestamp; version:string; reference:Measure; flow:Flow|null; forecast:Forecast|null;
  edge:Edge|null; ai:{status:string;direction:string;stance:string;reason:string;generatedAt:Timestamp}|null;
  comparisons:Comparison[]; source:string;
};
export type Portfolio = {
  status:string; asOf:Timestamp; positions:number; grossPct:Measure; netPct:Measure; hhi:Measure;
  btcEthCorrelation:Measure; pairedSamples:number; var95Bps:Measure; es95Bps:Measure; drawdownBps:Measure;
  stressDownBps:Measure; stressUpBps:Measure; weights:Record<string,number>; returnWindows?:number;
};
export type ShadowSummary = {
  samples:number; scored:number; mathScored:number; aiScored:number; disagreements:number; paired:number;
  programMeanBps:Measure; mathMeanBps:Measure; aiMeanBps:Measure; rejected:number; avoidedLosses:number; missedGains:number;
};
export type ShadowView = {
  version:'shadow-v2';mode:'SHADOW';ordersEnabled:false;venue:string;asOf:string;
  status:'ACTIVE'|'DISABLED'|'DEGRADED'|'WARMING_UP';markets:Flow[];rows:ShadowRow[];
  portfolio:Portfolio|null; summary:ShadowSummary; truncated:boolean;
};
export const groupKeys = ['ALL','BTC-USDT-SWAP','ETH-USDT-SWAP','TREND','RANGE','EXTREME','SIMULTANEOUS'] as const;
type OfflineGroup = {
  total:number; scored:number; mathScored:number; paired:number; rawBrier:Measure; brier:Measure; ece:Measure;
  programMeanBps:Measure; mathMeanBps:Measure; stressMeanBps:Measure;
};
type CompactReport = {
  schema:'shadow-replay/v2'; mode:'SHADOW'; ordersEnabled:false; autoPromote:false; sourceSha256:string;
  opportunities:9487; byGroup:Record<string,OfflineGroup>; summary:ShadowSummary; portfolio:Portfolio;
};
export const horizons=[15,30,60] as const;
export const periods=['training','validation','outOfSample','recent'] as const;
export const accounts=['rolling','stress','training','validation','validationStress','outOfSample','outOfSampleStress','recent','recentStress'] as const;
type Means = {paired:number; programMeanBps:Measure; mathMeanBps:Measure; stressMeanBps:Measure};
type Score = Means & {
  scored:number; mathScored:number; programStressMeanBps:Measure;
  sideOnly:{samples:number; changed:number; improved:number; worsened:number; originalMeanBps:Measure;
    retainedMeanBps:Measure; deltaMeanBps:Measure};
  nonFlat:Means & {long:number; short:number};
  counterfactual:{samples:number; longMeanBps:Measure; shortMeanBps:Measure; flatMeanBps:Measure};
};
export type ReportGroup = OfflineGroup & Score & {
  missingPrice:number; unknownFunding:number; available:number; flat:number; flatAvoidedLosses:number;
  flatMissedGains:number; rawEce:Measure; noSettlementScenario:Score;
};
type Groups = Record<string,ReportGroup>;
type Horizon = {byGroup:Groups; byPeriod:Groups; byYearUtc:Groups};
export type DetailedReport = CompactReport & {
  primaryMinutes:30; horizons:Record<number,Horizon>;
  periods:Record<string,{start:string;endExclusive:string}>;
  baseline:{originalOpportunities:number; retainedOpportunities:number; originalLong:number; originalShort:number;
    eligible:number; protected:number; retainedSideFlips:number;
    accounts:Record<string,{matched:number; scale:number; returnPct:number; drawdownPct:number}>};
};
export type OfflineShadow = CompactReport | DetailedReport;

function object(v:unknown):v is Record<string,unknown> {return !!v && typeof v==='object' && !Array.isArray(v);}
function text(v:unknown):v is string {return typeof v==='string' && !!v.length && v.length<=256;}
function count(v:unknown):v is number {return typeof v==='number' && Number.isSafeInteger(v) && v>=0;}
function measure(v:unknown) {return v===null || Number.isFinite(v);}
function date(v:unknown):v is string {return text(v) && Number.isFinite(Date.parse(v));}
function within(v:unknown,low:number,high:number) {
  return v===null || (typeof v==='number' && v>=low && v<=high);
}
export function probability(v:unknown) {
  return typeof v==='number' && v>=0 && v<=1 ? v : null;
}

// Java Instants can carry nanoseconds. Date.parse alone rounds two distinct observations to the same millisecond.
export function noLater(at:unknown, end:unknown, allowanceMs=0) {
  if (!date(at) || !date(end)) return false;
  const subms = (s:string) => (s.match(/\.(\d+)/)?.[1] ?? '').padEnd(9,'0').slice(3,9);
  const diff = Date.parse(at)-Date.parse(end)-allowanceMs;
  return diff < 0 || (diff === 0 && subms(at) <= subms(end));
}
export function aiStatus(row:ShadowRow,asOf:string) {
  const ai=row.ai;
  if (!ai || ai.status!=='VALID') return ai?.status || 'MISSING';
  if (!noLater(row.asOf,ai.generatedAt)) return 'INVALID';
  if (!noLater(ai.generatedAt,asOf)) return 'FUTURE';
  if (!noLater(ai.generatedAt,row.asOf,60000)) return 'LATE';
  if (ai.direction==='NEUTRAL') return 'ABSTAIN';
  return ['LONG','SHORT','FLAT'].includes(ai.direction)?'VALID':'INVALID';
}
export function aiBadge(row:ShadowRow,asOf:string) {
  const status=aiStatus(row,asOf);
  return status==='VALID'?row.ai?.stance:status;
}
export function modelSource(row:ShadowRow,asOf:string) {
  const {forecast,generatedAt,source}=row;
  if (!forecast || !noLater(row.asOf,generatedAt) || !noLater(generatedAt,asOf)
    || (forecast.trainedThrough!=null && (!date(forecast.trainedThrough) || noLater(row.asOf,forecast.trainedThrough)))) {
    return 'UNAVAILABLE';
  }
  if (source==='RETROSPECTIVE') return source;
  if (source!=='ONLINE') return 'UNAVAILABLE';
  return noLater(generatedAt,row.asOf,60000)?'ONLINE':'RETROSPECTIVE';
}
export function channel(feed:Feed) {
  if (feed==='ofi' || feed==='normalizedOfi' || feed==='multiOfi' || feed==='ofiZ') return 'books5';
  if (feed==='cvd' || feed==='cvdZ') return 'trades';
  return feed;
}
export function flowQuality(f:Flow, feed:Feed) {
  const key=channel(feed);
  const specific=f.quality[feed] || ((feed==='multiOfi' || feed==='normalizedOfi')?f.quality.ofi:undefined);
  if (!specific && feed!=='ofi' && feed!=='cvd') return 'MISSING';
  const status=f.quality[key] || 'MISSING';
  if (status!=='OK') return status;
  const clocks=[f.observedTimes[key],f.receivedTimes[key]];
  if (!clocks.every(date)) return 'MISSING';
  if (clocks.some(t=>noLater(f.asOf,t))) return 'FUTURE';
  if (!noLater(clocks[0],clocks[1])) return 'CLOCK_SKEW';
  return specific || status;
}
export function availableComparison(c:Comparison, asOf:string,signal?:string) {
  return (signal===undefined || noLater(signal,c.availableAt,-60000*c.minutes)) && noLater(c.availableAt,asOf)
    && ['AVAILABLE','MATURE','MATURED','SCORED'].includes(c.status);
}
export function summaryMeans(s:ShadowSummary) {
  const means = [s.programMeanBps,s.mathMeanBps,s.aiMeanBps];
  return s.paired>0 && means.every(Number.isFinite) ? means : [null,null,null];
}

function summary(v:unknown):v is ShadowSummary {
  return object(v) && count(v.samples) && count(v.scored) && count(v.mathScored) && count(v.aiScored)
    && count(v.paired) && count(v.disagreements) && count(v.rejected) && count(v.avoidedLosses) && count(v.missedGains)
    && Math.max(v.scored,v.mathScored,v.aiScored,v.rejected,v.disagreements)<=v.samples
    && v.paired<=Math.min(v.scored,v.mathScored,v.aiScored) && v.avoidedLosses+v.missedGains<=v.rejected
    && [v.programMeanBps,v.mathMeanBps,v.aiMeanBps].every(measure);
}
function portfolio(v:unknown):v is Portfolio {
  return object(v) && text(v.status) && (v.asOf===null || date(v.asOf)) && count(v.positions) && count(v.pairedSamples)
    && [v.grossPct,v.netPct,v.var95Bps,v.es95Bps,v.drawdownBps,v.stressDownBps,v.stressUpBps].every(measure)
    && within(v.hhi,0,1.000000001) && within(v.btcEthCorrelation,-1.000000001,1.000000001)
    && object(v.weights) && Object.entries(v.weights).every(([s,w])=>text(s) && typeof w==='number' && Math.abs(w)<=1);
}
function flow(f:unknown,venue:string,at:string,symbol?:string) {
  return object(f) && text(f.symbol) && (!symbol || f.symbol===symbol) && f.venue===venue && noLater(f.asOf,at)
    && object(f.quality) && object(f.observedTimes) && object(f.receivedTimes) && text(f.status)
    && Array.isArray(f.alerts) && f.alerts.every(text) && Object.values(f.quality).every(text)
    && [f.bids,f.asks].every(a=>Array.isArray(a) && a.every(object));
}
function event(r:unknown,venue:string,at:string) {
  if (!object(r) || !count(r.eventId) || !text(r.decisionId) || !text(r.symbol) || !date(r.asOf)
    || !noLater(r.asOf,at) || !Array.isArray(r.comparisons) || !r.comparisons.every(object)) return false;
  const {forecast:f,edge:e} = r;
  return (!r.flow || flow(r.flow,venue,r.asOf,r.symbol))
    && (!f || (object(f) && Array.isArray(f.reliability) && f.reliability.every(object)
      && Array.isArray(f.missing) && f.missing.every(text)))
    && (!e || (object(e) && Array.isArray(e.stress) && e.stress.every(object)
      && Array.isArray(e.missing) && e.missing.every(text)));
}
export function isShadowView(v:unknown,expectedVenue?:string):v is ShadowView {
  if (!object(v) || v.version!=='shadow-v2' || v.mode!=='SHADOW' || v.ordersEnabled!==false
    || !text(v.venue) || (expectedVenue && expectedVenue!==v.venue) || !date(v.asOf)
    || !['ACTIVE','DISABLED','DEGRADED','WARMING_UP'].includes(String(v.status))) return false;
  const {venue,asOf} = v;
  return Array.isArray(v.rows) && v.rows.every(r=>event(r,venue,asOf))
    && Array.isArray(v.markets) && v.markets.every(m=>flow(m,venue,asOf))
    && (v.portfolio===null || portfolio(v.portfolio)) && summary(v.summary);
}
function group(g:unknown):g is OfflineGroup {
  return object(g) && count(g.total) && count(g.scored) && count(g.mathScored) && count(g.paired)
    && g.scored<=g.total && g.mathScored<=g.total && g.paired<=Math.min(g.scored,g.mathScored)
    && within(g.brier,0,2) && within(g.rawBrier,0,2) && within(g.ece,0,1)
    && [g.programMeanBps,g.mathMeanBps,g.stressMeanBps].every(measure);
}
const hasValues = (n:number,...values:unknown[])=>values.every(v=>n?Number.isFinite(v):v===null);
const hash = (v:unknown)=>text(v) && /^[0-9a-f]{64}$/i.test(v);
function score(s:unknown):s is Score {
  if (!object(s) || !count(s.scored) || !count(s.paired) || s.paired!==s.mathScored || s.paired>s.scored
    || !hasValues(s.paired,s.programMeanBps,s.mathMeanBps,s.stressMeanBps,s.programStressMeanBps)) return false;
  const {sideOnly:d,nonFlat:n,counterfactual:c}=s;
  if (!object(d) || d.samples!==s.scored || !count(d.changed) || !count(d.improved) || !count(d.worsened)
    || d.changed>s.scored || d.improved+d.worsened>d.changed
    || !hasValues(s.scored,d.originalMeanBps,d.retainedMeanBps,d.deltaMeanBps)
    || (s.scored && Math.abs(Number(d.originalMeanBps)+Number(d.deltaMeanBps)-Number(d.retainedMeanBps))>1e-8)) return false;
  return object(n) && count(n.paired) && count(n.long) && count(n.short) && n.long+n.short===n.paired
    && n.paired<=s.paired && d.changed<=n.paired && hasValues(n.paired,n.programMeanBps,n.mathMeanBps,n.stressMeanBps)
    && object(c) && c.samples===s.scored && c.flatMeanBps===(s.scored?0:null)
    && hasValues(s.scored,c.longMeanBps,c.shortMeanBps);
}
function reportGroup(g:unknown):g is ReportGroup {
  if (!object(g)) return false;
  const {missingPrice,unknownFunding,available,flat,flatAvoidedLosses,flatMissedGains,rawEce,noSettlementScenario:z}=g;
  return group(g) && score(g) && count(missingPrice) && count(unknownFunding)
    && g.scored+unknownFunding+missingPrice===g.total && count(available) && available<=g.total
    && count(flat) && flat+g.nonFlat.paired===g.paired && count(flatAvoidedLosses)
    && count(flatMissedGains) && flatAvoidedLosses+flatMissedGains<=flat
    && within(rawEce,0,1) && hasValues(g.paired,g.rawBrier,g.brier,rawEce,g.ece)
    && score(z) && z.scored===g.total-missingPrice && z.paired>=g.paired && z.paired<=available;
}
function groups(v:unknown):v is Groups {
  return object(v) && Object.values(v).every(reportGroup);
}
function partition(all:ReportGroup,parts:ReportGroup[]) {
  if (parts.some(part=>!part)) return false;
  const counts=(g:ReportGroup)=>[g.total,g.scored,g.paired,g.available,g.missingPrice,g.unknownFunding,
    g.flat,g.flatAvoidedLosses,g.flatMissedGains,g.nonFlat.long,g.nonFlat.short,
    g.sideOnly.changed,g.sideOnly.improved,g.sideOnly.worsened,g.noSettlementScenario.paired];
  const entries=parts.map(counts);
  return counts(all).every((n,i)=>n===entries.reduce((sum,c)=>sum+c[i],0));
}
function horizon(h:unknown,main:Groups):h is Horizon {
  if (!object(h) || !groups(h.byGroup) || !groups(h.byPeriod) || !groups(h.byYearUtc)) return false;
  const {byGroup:g,byPeriod:p,byYearUtc:y}=h;
  if (!Object.keys(main).every(k=>main[k].total===g[k]?.total) || !periods.every(key=>p[key])
    || !Object.keys(y).every(k=>/^\d{4}$/.test(k)) || g.PROTECTED?.sideOnly.changed!==0
    || g.PROTECTED.noSettlementScenario.sideOnly.changed!==0) return false;
  return partition(g.ALL,[g['BTC-USDT-SWAP'],g['ETH-USDT-SWAP']]) && partition(g.ALL,[g.LONG,g.SHORT])
    && partition(g.ALL,[g.ELIGIBLE,g.PROTECTED]) && partition(g.ALL,periods.map(key=>p[key]))
    && partition(g.ALL,Object.values(y));
}
function details(v:Record<string,unknown>) {
  const {baseline:b,availability:a,horizons:h,periods:p,byGroup:g}=v;
  if (!object(b) || !object(h) || !object(p) || !object(a) || !groups(g) || v.primaryMinutes!==30
    || a.historicalL2!==false || a.historicalAi!==false || a.observedFlow!==false || a.archivedRejections!==false
    || a.lowLiquidity!=='UNKNOWN' || a.costSource!=='MODELED' || b.policy!=='FROZEN_V1_A_ONLY'
    || b.originalOpportunities!==v.opportunities || b.retainedOpportunities!==v.opportunities
    || b.entriesWithSizeAndBrackets!==v.opportunities || !count(b.retainedSideFlips)
    || b.originalLong!==g.LONG?.total || b.originalShort!==g.SHORT?.total
    || b.eligible!==g.ELIGIBLE?.total || b.protected!==g.PROTECTED?.total
    || !count(b.eligible) || b.retainedSideFlips>b.eligible || b.retainedSideFlips<g.ALL.sideOnly.changed) return false;
  const {risk,signedHorizonPairs:pairs,accounts:ledger}=b;
  if (!object(risk) || !hash(risk.before) || risk.before!==risk.after || !object(pairs) || !object(ledger)) return false;
  let end:unknown;
  for (const key of periods) {
    const span=p[key];
    if (!object(span) || !noLater(span.start,span.endExclusive) || noLater(span.endExclusive,span.start)
      || (end && !noLater(end,span.start))) return false;
    end=span.endExclusive;
  }
  for (const n of horizons) {
    const pair=pairs[n],window=h[n];
    if (!object(pair) || !hash(pair.before) || pair.before!==pair.after || pair.matched!==v.opportunities
      || !horizon(window,g)) return false;
    if (n===30 && !Object.keys(g).every(k=>JSON.stringify(g[k])===JSON.stringify(window.byGroup[k]))) return false;
  }
  return accounts.every(key=>{
    const account=ledger[key];
    return object(account) && hash(account.beforeSha256) && account.beforeSha256===account.afterSha256
      && count(account.matched) && account.scale===(/stress/i.test(key)?2:1)
      && Number.isFinite(account.returnPct) && Number.isFinite(account.drawdownPct);
  });
}
export function isOfflineShadow(v:unknown):v is OfflineShadow {
  if (!object(v) || v.schema!=='shadow-replay/v2' || v.mode!=='SHADOW' || v.ordersEnabled!==false
    || v.autoPromote!==false || !hash(v.sourceSha256)
    || v.opportunities!==9487 || !object(v.byGroup) || !summary(v.summary) || !portfolio(v.portfolio)) return false;
  const {summary:s,byGroup:g} = v;
  if (!groupKeys.every(k=>group(g[k])) || Object.values(g).some(item=>!group(item))) return false;
  const groups = g as Record<string,OfflineGroup>;
  const extended=['primaryMinutes','baseline','periods','availability','horizons'].some(k=>k in v) || 'sideOnly' in groups.ALL;
  return groups.ALL.total===v.opportunities && groups['BTC-USDT-SWAP'].total+groups['ETH-USDT-SWAP'].total===v.opportunities
    && s.samples===v.opportunities && s.scored===groups.ALL.scored && s.mathScored===groups.ALL.mathScored
    && s.aiScored===0 && s.disagreements===0 && s.paired===0
    && s.rejected===0 && [s.aiMeanBps,s.programMeanBps,s.mathMeanBps].every(value=>value===null)
    && (!extended || details(v));
}
