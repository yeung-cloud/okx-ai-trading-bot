// Synthetic counts and prices for browser and unit tests. No live market data.
export const btc = 'BTC-USDT-SWAP';
export const eth = 'ETH-USDT-SWAP';
const asOf = '2026-01-06T10:00:12Z';
const generatedAt = '2026-01-06T10:00:15Z';
const observed = '2026-01-06T10:00:10Z';
const received = '2026-01-06T10:00:11Z';
const channels = ['books5','trades','open-interest','funding-rate','ofi','multiOfi','normalizedOfi','cvd','ofiZ','cvdZ'];
const channelsOf = value => Object.fromEntries(channels.map(key=>[key,value]));
export function flow(symbol=btc) {
  return {
    symbol, asOf, observedAt:observed, receivedAt:received, venue:'DEMO', status:'OK',
    ofi:18.5, normalizedOfi:.23, multiOfi:24, cvd:-2.5, ofiZ:1.72, cvdZ:-.35, spreadBps:2,
    fundingRate:.000125, nextFundingAt:'2026-01-06T16:00:00Z',
    bids:[{price:9999,size:15},{price:9998,size:4}], asks:[{price:10001,size:10},{price:10002,size:5}],
    alerts:['DEPTH_DROP'], bidDepth:19, askDepth:15, depthChangePct:-12.3, priceChangePct:1.3,
    openInterest:12345,openInterestChangePct:.32,quality:channelsOf('OK'),
    observedTimes:channelsOf(observed),receivedTimes:channelsOf(received),bookSamples:28,tradeSamples:132,
  };
}
const side = (side,grossEvBps)=>({side,grossEvBps,feesBps:10,spreadBps:2,impactBps:1,latencyBps:0,
  fundingBps:0,totalCostBps:13,netEvBps:grossEvBps-13,winBps:52,lossBps:38,kelly:side==='LONG'?.08:0});
const fill = averagePrice=>({status:'FILLED',requested:2,filled:2,averagePrice,impactBps:.5,levels:1});
const ai = {status:'VALID',direction:'SHORT',stance:'DISSENT',reason:'卖盘回补加快',generatedAt};
export const row = {
  eventId:77, decisionId:'test+entry/77',symbol:btc,stage:'REJECTED',programSide:'LONG',regime:'TREND',asOf,generatedAt,
  version:'shadow-v2',reference:10000,source:'ONLINE',flow:flow(),ai,
  forecast:{raw:{pUp:.64,pDown:.29,pFlat:.07},calibrated:{pUp:.60,pDown:.32,pFlat:.08},samples:120,
    meanUpBps:60,meanDownBps:50,group:'BTC/TREND',trainedThrough:'2026-01-06T09:58:00Z',
    reliability:[{index:5,samples:40,predicted:.56,observed:.53},{index:6,samples:80,predicted:.65,observed:.7}],
    brier:.51,ece:.0433,upInterval:{low:.5,high:.71},downInterval:{low:.21,high:.45},missing:[]},
  edge:{direction:'LONG',source:'BOOK',buy:fill(10001),sell:fill(9999),longSide:side('LONG',20),shortSide:side('SHORT',-20),
    stress:[{scenario:'DOUBLE_COST',longNetEvBps:-6,shortNetEvBps:-46,direction:'FLAT'}],missing:[]},
  comparisons:[15,30,60].map(minutes=>({minutes,status:minutes===60?'PENDING':'AVAILABLE',
    availableAt:minutes===60?null:'2026-01-06T10:'+minutes+':12Z',
    moveBps:minutes===60?null:20,longBps:minutes===60?null:7,shortBps:minutes===60?null:-33,
    flatBps:minutes===60?null:0,programBps:minutes===60?null:7,mathBps:minutes===60?null:7,aiBps:minutes===60?null:-33})),
};
const portfolio={status:'OK',asOf,positions:2,grossPct:100,netPct:0,hhi:.5,btcEthCorrelation:.62,pairedSamples:80,
  var95Bps:42,es95Bps:61,drawdownBps:35,stressDownBps:-9,stressUpBps:7,weights:{[btc]:.5,[eth]:-.5}};
const summary={samples:1,scored:1,mathScored:1,aiScored:1,disagreements:1,paired:1,programMeanBps:7,mathMeanBps:7,
  aiMeanBps:-33,rejected:1,avoidedLosses:0,missedGains:1};
export const live = {version:'shadow-v2',mode:'SHADOW',ordersEnabled:false,venue:'DEMO',
  asOf:'2026-01-06T10:45:00Z',status:'ACTIVE',markets:[flow(),flow(eth)],rows:[row],portfolio,summary,truncated:false};
const group = total=>({total,scored:total,mathScored:total,paired:total,rawBrier:.61,brier:.5,ece:.038,
  programMeanBps:2,mathMeanBps:3,stressMeanBps:-9});
export const offline = {schema:'shadow-replay/v2',mode:'SHADOW',ordersEnabled:false,autoPromote:false,
  sourceSha256:'abcd'.repeat(16),opportunities:9487,
  byGroup:{ALL:group(9487),[btc]:group(5000),[eth]:group(4487),TREND:group(5000),RANGE:group(4200),
    EXTREME:group(287),SIMULTANEOUS:group(40)},
  summary:{...summary,samples:9487,scored:9487,mathScored:9487,aiScored:0,paired:0,disagreements:0,
    programMeanBps:null,mathMeanBps:null,aiMeanBps:null,rejected:0,avoidedLosses:0,missedGains:0},portfolio};

// Extended replay schema, with the same primary 30-minute counts as the compact fixture.
function fullGroup(total) {
  const mean=n=>total?n:null;
  const scores={scored:total,paired:total,mathScored:total,programMeanBps:mean(2),mathMeanBps:mean(2),
    stressMeanBps:mean(-10),programStressMeanBps:mean(-10),
    sideOnly:{samples:total,originalMeanBps:mean(2),retainedMeanBps:mean(2),deltaMeanBps:mean(0),changed:0,improved:0,worsened:0},
    counterfactual:{samples:total,longMeanBps:mean(2),shortMeanBps:mean(-26),flatMeanBps:mean(0)},
    nonFlat:{paired:total,long:total,short:0,programMeanBps:mean(2),mathMeanBps:mean(2),stressMeanBps:mean(-10)}};
  return {...scores,total,missingPrice:0,unknownFunding:0,flat:0,flatAvoidedLosses:0,flatMissedGains:0,
    available:total,rawBrier:mean(.61),brier:mean(.5),rawEce:mean(.05),ece:mean(.038),noSettlementScenario:structuredClone(scores)};
}
export function detailedReport() {
  const byGroup=Object.fromEntries(Object.entries({...offline.byGroup,LONG:{total:5000},SHORT:{total:4487},
    PROTECTED:{total:287},ELIGIBLE:{total:9200},LOW_LIQUIDITY:{total:0},LOW_LIQUIDITY_PROXY:{total:10}})
    .map(([k,g])=>[k,fullGroup(g.total)]));
  const names=['training','validation','outOfSample','recent'];
  const byPeriod=Object.fromEntries(names.map((k,i)=>[k,fullGroup([4000,2000,3389,98][i])]));
  const periods=Object.fromEntries(names.map((k,i)=>[k,{start:(2022+i)+'-01-01T00:00:00Z',endExclusive:(2023+i)+'-01-01T00:00:00Z'}]));
  const sha=offline.sourceSha256;
  const pairs=[15,30,60].map(n=>[n,{before:sha,after:sha,matched:9487}]);
  const accounts=['rolling','stress','training','validation','validationStress','outOfSample','outOfSampleStress','recent','recentStress'];
  return {...structuredClone(offline),primaryMinutes:30,byGroup,periods,
    horizons:Object.fromEntries(pairs.map(([minutes])=>[minutes,structuredClone({byGroup,byPeriod,byYearUtc:{2022:fullGroup(9487)}})])),
    availability:{historicalL2:false,historicalAi:false,observedFlow:false,archivedRejections:false,lowLiquidity:'UNKNOWN',costSource:'MODELED'},
    baseline:{policy:'FROZEN_V1_A_ONLY',originalOpportunities:9487,retainedOpportunities:9487,entriesWithSizeAndBrackets:9487,
      originalLong:5000,originalShort:4487,eligible:9200,protected:287,retainedSideFlips:0,risk:{before:sha,after:sha},
      signedHorizonPairs:Object.fromEntries(pairs),accounts:Object.fromEntries(accounts.map(k=>[k,{
        beforeSha256:sha,afterSha256:sha,matched:100,scale:/stress/i.test(k)?2:1,returnPct:-1.5,drawdownPct:2.2}]))}};
}
