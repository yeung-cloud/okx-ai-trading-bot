import { test } from 'node:test';
import assert from 'node:assert/strict';
import { evidenceUrl, selectDepth, orderBins, asContract, chartData, briefValue } from './research.ts';

test('news links cannot run code, leak credentials or bypass URL checks', () => {
  for (const url of [null,'javascript:alert(0)','//example.org','http://example.org',
    'https://user:p@example.org/','https://example.org/\nnext','data:text/html,test','https://example.org/a?access_token=fake'])
    assert.equal(evidenceUrl(url), undefined);
  assert.equal(evidenceUrl('https://example.org/en/help/notice'), 'https://example.org/en/help/notice');
});

test('depth chart keeps zeros, excludes missing or stale depths and includes a selected row outside the main slice', () => {
  const metric = (value, status='OK') => ({value,status});
  const list = Array.from({length:18},(_,i) => ({symbol:String(i),metrics:{
    bidDepth:metric(i),askDepth:metric(i*2,i === 0 ? 'STALE':'OK')}}));
  list[2].metrics = {};
  const result = selectDepth(list,'17');
  assert.equal(result.length,12);
  assert.deepEqual(result[0],{symbol:'0',bid:0,ask:null});
  assert.equal(result.at(-1).symbol,'17');
  assert.equal(result.find(v => v.symbol==='2'),undefined);
});

test('execution buckets treat favourable fills as negative, exclude unknown slippage and count only valid data', () => {
  assert.deepEqual(orderBins([-2.3,0,0.1,1,1.1,3,5,15,undefined,NaN,null].map(adverseBps=>({adverseBps}))),
    [1,1,2,2,1,1]);
  assert.equal(asContract(' btc '),'BTC-USDT-SWAP');
  assert.equal(asContract('1000pepe-usdt-swap'),'1000PEPE-USDT-SWAP');
  assert.equal(asContract('ETH-USDT'),'ETH-USDT-SWAP');
  assert.equal(asContract(''),'');
  assert.equal(briefValue({evil:1}), '—');
  assert.equal(briefValue(0),'0');
});

test('only decisions and real confirmed price observations are placed on replay candles', () => {
  const at = '2026-01-05T10:00:05Z';
  const candle = {time:'2026-01-05T10:00:00Z',open:90,high:101,low:87,close:98,volume:8,knownAtDecision:false};
  const data = chartData({candles:[candle], sample:{at,reference:99},events:[
    {stage:'AUTHORIZED',at,price:92,facts:{orderPrice:92,stop:80,signal:{target:112}}},
    {stage:'UNKNOWN',at,price:96,facts:{}},
    {stage:'FILL',at,price:92.5,facts:{executedAt:at,side:'buy'}},
    {stage:'FILL',at,price:91,facts:{executedAt:null,side:'buy'}},
    {stage:'FILL',at,price:77,facts:{executedAt:'2026-01-05T12:30:00Z',side:'sell'}}
  ]},false);
  assert.equal(data.bars.length,1);
  assert.deepEqual(data.markers.map(v=>[v.side,v.price]),[['signal',99],['buy',92.5]]);
  assert.deepEqual(data.lines.map(v=>v.price),[92,80,112]);
  assert.equal(chartData({candles:[candle],events:[]},true).bars.length,0);
});

test('a rejected candidate does not produce an order price or fill', () => {
  const proposal = {candles:[],events:[{stage:'REJECTED',facts:{signal:{price:96,stop:80,target:120}}}]};
  const reviewed = chartData(proposal,false);
  assert.deepEqual(reviewed.lines.map(m=>m.label),['信号参考价','计划止损','计划止盈']);
  assert.equal(reviewed.markers.length,0);
  assert.deepEqual(chartData(proposal,true).lines,[]);
});

