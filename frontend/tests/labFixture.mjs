function counts(locked,scored,flat,missing) {
  const row = {locked, changed:0, available:locked, gained30:0,lost30:0};
  for (const n of [15,30,60]) Object.assign(row,{
    ['correct'+n]:Math.floor(scored/2), ['scored'+n]:scored, ['flat'+n]:flat, ['missing'+n]:missing,
  });
  return {...row,byRegime:{trend:{...row,bySide:{long:row},byOriginalSide:{long:row}}}};
}
const fixed = {rolling:counts(4,2,1,1),training:counts(2,2,0,0),validation:counts(1,0,1,0),
  outOfSample:counts(1,0,0,1),recent:counts(4,2,1,1)};
const cash = { trades: 4, net: 0, fees: 0, slippage: 0, funding: 0, sharpe: null, drawdownPct: 0, returnPct: 0,
  byRegime: {}, unverifiedEntries: 0, delayedExits: 0 };
const periods = ['rolling','training','validation','outOfSample','recent'];
const map = (names, value) => Object.fromEntries(names.map(k => [k, value]));
const baseline = { id: 'A', name: 'reference', status:'EVALUATED', reason:null,
  coverage:{available:4,eligible:4}, fixed,
  portfolio:map([...periods,'validationStress','outOfSampleStress','stress','recentStress'],cash) };
export const report = {schema:'quant-lab/v1', status:'BLOCKED', ordersEnabled:false, autoPromote:false,
  mode:'OFFLINE_RESEARCH', universe:['BTC-USDT-SWAP','ETH-USDT-SWAP'], ablations:[],
  audit: { rolling:{locked:4},recent:{locked:4}, reproduction:map(['rolling','recent','stress'],{matched:4,mismatches:0}) },
  groups:[baseline,...'BCDEFGH'.split('').map(id=>({id,name:id,coverage:{available:0,eligible:4},
    status:'INSUFFICIENT_DATA',reason:'insufficient',fixed:null,portfolio:null}))], reasons:['test']};
