import { test, expect } from '@playwright/test';
import { join, resolve } from 'node:path';
import { existsSync, readFileSync } from 'node:fs';
import { btc, detailedReport, eth, flow, live, offline, row } from './shadowFixture.mjs';

const site = 'https://shadow.test';
const dist = resolve(process.env.QUANT_TEST_DIST || 'dist');
const user = 'shadow-fixture';
const session = {authenticated:true,username:user,role:'USER',token:'fake-shadow-session'};
test.use({
  serviceWorkers:'block',
  launchOptions:{executablePath:process.env.CHROME_PATH || undefined,
    args:['--host-resolver-rules=MAP * ~NOTFOUND','--disable-background-networking']},
});

async function setup(page,data=structuredClone(live),onMarket) {
  const errors=[], calls=[];
  const context=page.context();
  page.on('pageerror',e=>errors.push(e.message));
  await context.routeWebSocket('**/*',socket=>{errors.push('Unexpected socket'); void socket.close();});
  await context.route('**/*',async route=>{
    const req=route.request(), {origin,pathname,searchParams}=new URL(req.url());
    const reject=()=>{errors.push('Unexpected '+req.method()+' '+pathname);return route.abort();};
    if (origin!==site || req.method()!=='GET') return reject();
    if (pathname==='/' || /^\/(assets\/[\w.-]+|favicon\.svg)$/.test(pathname)) {
      const path=join(dist,pathname==='/'?'index.html':pathname);
      return existsSync(path)?route.fulfill({path}):reject();
    }
    if (!pathname.startsWith('/api/quant/') || req.headers().authorization!=='Bearer '+session.token) return reject();
    const send=(json,status=200)=>route.fulfill({json,status,headers:{'X-Quant-Environment':'DEMO'}});
    const path=pathname.slice('/api/quant/'.length);
    const symbol=searchParams.get('symbol'),decisionId=searchParams.get('decisionId');
    const marketsOnly=searchParams.get('marketsOnly');
    calls.push({path,symbol,decisionId,marketsOnly});
    if (path==='auth/session') return send(session);
    if (path==='terminal') return send({username:user,mode:'DEMO',engine:'READY',paired:false,bound:true,
      alerts:[],running:0,holding:0,pending:0});
    if (path==='system/runtime-status') return send({tradingMode:'DEMO',tradingEngine:'READY',okxRest:'CONNECTED',
      publicWebSocket:'CONNECTED',privateWebSocket:'CONNECTED',strategyEngine:'AUTO_RUNNING'});
    if (path==='research/decisions') return send({events:[],reports:{},before:null});
    if (path==='research/replay') return send({events:[],reports:{},candles:[],executions:[],sample:null,truncated:false});
    if (path!=='research/shadow' || searchParams.get('limit')!=='80') return reject();
    if (marketsOnly==='true') {
      const status=await onMarket?.();
      if (status) return send({message:'Market fixture failed'},status);
      const asOf=data.markets[0]?.asOf || data.asOf;
      return send({...data,asOf,rows:[],truncated:false,
        portfolio:{status:'UNAVAILABLE',asOf,positions:0,grossPct:null,netPct:null,hhi:null,btcEthCorrelation:null,
          pairedSamples:0,var95Bps:null,es95Bps:null,drawdownBps:null,stressDownBps:null,stressUpBps:null,weights:{},returnWindows:0},
        markets:data.markets.filter(f=>!symbol || symbol===f.symbol),
        summary:{samples:0,scored:0,mathScored:0,aiScored:0,disagreements:0,paired:0,rejected:0,
          avoidedLosses:0,missedGains:0,programMeanBps:null,mathMeanBps:null,aiMeanBps:null}});
    }
    if (marketsOnly!==null) return reject();
    return send({...data,markets:data.markets.filter(f=>!symbol || symbol===f.symbol),
      rows:data.rows.filter(r=>(!symbol || symbol===r.symbol) && (!decisionId || decisionId===r.decisionId))});
  });
  await page.addInitScript(({user,token})=>{
    localStorage.setItem('quant.auth.user',user);
    localStorage.setItem('quant.auth.token',token);
    localStorage.setItem('quant.auth.sessionId','fake-shadow-group');
    sessionStorage.setItem('quant.expectedMode','DEMO');
  },{user,token:session.token});
  return {calls,errors};
}
const go=(page,query='')=>page.goto(site+'/#/shadow'+query);
const title=(page,name)=>page.getByRole('heading',{name,exact:true});
const tab=(page,name)=>page.getByRole('navigation',{name:'研究视图'}).getByRole('link',{name,exact:true}).click();
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const upload=value=>({name:'sample.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(value))});
const fits=async page=>expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth-innerWidth)).toBeLessThanOrEqual(1);
async function openMarketTabWithClock(page) {
  // Let authentication and lazy module loading finish before advancing the poll clock by hand.
  await page.clock.install({time:new Date('2026-01-06T10:00:00Z')});
  await go(page,'?view=offline');
  await expect(title(page,'BTC / ETH 离线回放')).toBeVisible();
  await page.clock.pauseAt(new Date('2026-01-06T10:00:12Z'));
  await tab(page,'公开市场');
}
async function capture(page,name){
  if (process.env.QUANT_TEST_SCREENSHOTS) {
    await page.evaluate(()=>document.fonts.ready);
    await page.screenshot({path:join(process.env.QUANT_TEST_SCREENSHOTS,'shadow-'+name+'.png'),animations:'disabled'});
  }
}

test('shadow deep link keeps event identity, calibrated probabilities, execution estimates and delayed outcomes separate',async({page})=>{
  const {errors,calls}=await setup(page);
  await go(page,'?'+new URLSearchParams({decisionId:row.decisionId,event:'77'}));
  await expect(title(page,btc+' · #77')).toBeVisible();
  await expect(page.getByText(row.ai.reason)).toBeVisible();
  await expect(page.getByLabel('预测置信度与实际命中率').locator('canvas').first()).toBeVisible();
  await expect(title(page,'多空净期望 · 30 分钟')).toBeVisible();
  await expect(title(page,'盘口成交模拟')).toBeVisible();
  await expect(page.getByRole('table').filter({hasText:'Kelly 参考'}).getByRole('cell',{name:'8%',exact:true})).toBeVisible();
  await expect(title(page,'被拒信号反事实')).toBeVisible();
  await expect(page.getByRole('row').filter({hasText:'60 min'})).toContainText('未到期');
  await fits(page);
  await capture(page,'signal');
  await page.getByText('查看校准分箱').click();
  await expect(page.getByText('53%',{exact:true})).toBeVisible();
  await tab(page,'样本对照');
  await button(page,'仅被拒信号').click();
  await expect(page.getByRole('row').filter({hasText:'BTC · #77'})).toContainText('-33');
  await tab(page,'组合风险');
  await expect(title(page,'假设组合风险')).toBeVisible();
  await expect(page.getByText('-50%',{exact:true})).toBeVisible();
  await tab(page,'信号研究');
  const detail=page.locator('section').filter({has:title(page,btc+' · #77')});
  await expect(detail.getByRole('link',{name:'交易复盘',exact:true})).toHaveAttribute('href',
    '#/replay?'+new URLSearchParams({decisionId:row.decisionId}));
  await detail.getByRole('link',{name:'交易复盘',exact:true}).click();
  await expect(page).toHaveURL(site+'/#/replay?'+new URLSearchParams({decisionId:row.decisionId}));
  expect(calls.some(c=>c.path==='research/shadow' && c.decisionId===row.decisionId)).toBe(true);
  expect(errors).toEqual([]);
});

test('shadow market paging, stale inputs, symbol filters and mobile layout',async({page})=>{
  await page.setViewportSize({width:375,height:812});
  const data=structuredClone(live);
  data.markets[0].quality.trades='STALE';
  data.markets[0].cvd=999123;
  data.markets.push(...Array.from({length:16},(_,i)=>flow('T'+i+'-USDT-SWAP')));
  const {errors,calls}=await setup(page,data);
  await go(page,'?view=markets');
  await expect(title(page,'公开市场覆盖')).toBeVisible();
  await expect(page.getByText('已过期',{exact:true}).first()).toBeVisible();
  await expect(page.getByText(/999,?123/)).toHaveCount(0);
  await expect(page.getByText('聚合成交条数',{exact:true}).locator('..').locator('dd')).toHaveText('—');
  await fits(page);
  await capture(page,'market-mobile');
  await button(page,'下一页').click();
  await button(page,'T15').click();
  await expect(page.getByText('T15-USDT-SWAP',{exact:true})).toBeVisible();
  await page.getByLabel('合约',{exact:true}).fill('eth');
  await button(page,'筛选').click();
  await expect(page.getByText(eth,{exact:true})).toBeVisible();
  await page.getByRole('link',{name:'查看合约信号'}).click();
  await expect(page.getByText('当前范围暂无影子信号。')).toBeVisible();
  await button(page,'清空合约').click();
  await expect(title(page,'概率校准')).toBeVisible();
  await fits(page);
  await capture(page,'signal-mobile');
  expect(calls.some(c=>c.symbol===eth)).toBe(true);
  expect(calls.some(c=>c.path==='research/shadow' && c.symbol===eth && c.marketsOnly==='true')).toBe(true);
  expect(calls.some(c=>c.path==='research/shadow' && c.symbol===eth && c.marketsOnly===null)).toBe(true);
  expect(errors).toEqual([]);
});

test('shadow markets poll only while visible, hide failed data, and never poll offline',async({page})=>{
  const data=structuredClone(live);
  let status;
  const {errors,calls}=await setup(page,data,()=>status);
  const queries=()=>calls.filter(c=>c.path==='research/shadow');
  const visible=state=>page.evaluate(value=>{
    Object.defineProperty(document,'visibilityState',{value,configurable:true});
    document.dispatchEvent(new Event('visibilitychange'));
  },state);
  await openMarketTabWithClock(page);
  await expect(title(page,'公开市场覆盖')).toBeVisible();
  expect(queries().map(c=>c.marketsOnly)).toEqual(['true']);
  const count=page.getByText('聚合成交条数',{exact:true}).locator('..').locator('dd');
  await expect(count).toHaveText('132');
  await expect(page.getByText(/快照时点前 5 秒/)).toBeVisible();
  await page.clock.runFor(2999);
  expect(queries()).toHaveLength(1);
  data.markets[0].tradeSamples=151;
  await page.clock.runFor(1);
  await expect(count).toHaveText('151');
  await visible('hidden');
  await page.clock.runFor(9000);
  expect(queries()).toHaveLength(2);
  data.markets[0].status='DISCONNECTED';
  data.markets[0].quality.trades='DISCONNECTED';
  data.markets[0].quality.books5='DISCONNECTED';
  data.markets[0].tradeSamples=0;
  await visible('visible');
  await expect(count).toHaveText('—');
  await expect(page.getByText('已断开',{exact:true}).first()).toBeVisible();
  expect(queries()).toHaveLength(3);
  status=503;
  await page.clock.runFor(3000);
  await expect(page.getByText(/行情刷新失败，已隐藏旧快照/)).toBeVisible();
  await expect(title(page,'公开市场覆盖')).toHaveCount(0);
  status=undefined;
  data.markets[0]=flow();
  await page.clock.runFor(3000);
  await expect(count).toHaveText('132');
  await tab(page,'离线回放');
  await expect(title(page,'BTC / ETH 离线回放')).toBeVisible();
  await page.clock.runFor(9000);
  expect(queries().map(c=>c.marketsOnly)).toEqual(Array(5).fill('true'));
  expect(errors).toEqual([]);
});

test('shadow markets do not overlap a stalled request or accept its late response after leaving',async({page})=>{
  let release;
  const blocked=new Promise(resolve=>{release=resolve;});
  const {errors,calls}=await setup(page,structuredClone(live),()=>blocked);
  const queries=()=>calls.filter(c=>c.path==='research/shadow');
  await openMarketTabWithClock(page);
  await expect.poll(()=>queries().map(c=>c.marketsOnly)).toEqual(['true']);
  await page.clock.runFor(3200);
  expect(queries()).toHaveLength(1);
  await expect(page.getByText(/行情刷新失败，已隐藏旧快照/)).toBeVisible();
  await tab(page,'信号研究');
  await expect(title(page,'概率校准')).toBeVisible();
  release();
  await page.clock.runFor(6500);
  await expect(title(page,'概率校准')).toBeVisible();
  await expect(title(page,'公开市场覆盖')).toHaveCount(0);
  expect(queries().map(c=>c.marketsOnly)).toEqual(['true',null]);
  expect(errors).toEqual([]);
});

test('shadow manual market refresh gets a full interval even near a polling deadline',async({page})=>{
  const data=structuredClone(live);
  let release,requests=0;
  const blocked=new Promise(resolve=>{release=resolve;});
  const {errors}=await setup(page,data,()=>++requests===2?blocked:undefined);
  await openMarketTabWithClock(page);
  await expect(title(page,'公开市场覆盖')).toBeVisible();
  await page.clock.runFor(2900);
  data.markets[0].tradeSamples=712;
  await button(page,'刷新').click();
  await expect.poll(()=>requests).toBe(2);
  await page.clock.runFor(200);
  release();
  await expect(page.getByText('聚合成交条数',{exact:true}).locator('..').locator('dd')).toHaveText('712');
  await page.clock.runFor(2799);
  expect(requests).toBe(2);
  await page.clock.runFor(1);
  await expect.poll(()=>requests).toBe(3);
  await button(page,'切换到英文').click();
  await expect(page.getByText('Aggregated trade records',{exact:true})).toBeVisible();
  await expect(page.getByText(/five seconds before the snapshot/)).toBeVisible();
  expect(errors).toEqual([]);
});

test('shadow disabled, warming and mismatched snapshots fail closed without synthetic values',async({page})=>{
  const data=structuredClone(live);
  data.status='WARMING_UP';
  data.summary={...data.summary,paired:0,aiScored:0,disagreements:0,programMeanBps:null,mathMeanBps:null,aiMeanBps:null};
  data.rows[0]={...row,flow:null,ai:null,edge:null,forecast:null,comparisons:[]};
  const {errors}=await setup(page,data);
  await go(page);
  await expect(page.getByText(/正在积累样本/)).toBeVisible();
  await expect(page.getByText(/缺失或迟到/)).toBeVisible();
  await expect(page.getByText(/未保存当时/)).toBeVisible();
  await tab(page,'样本对照');
  await expect(page.getByRole('row').filter({hasText:'程序'}).filter({hasText:'—'}).first()).toBeVisible();
  data.status='DISABLED';
  await button(page,'刷新').click();
  await expect(page.getByText(/本盘未启用/)).toBeVisible();
  data.venue='LIVE';
  await button(page,'刷新').click();
  await expect(page.getByText(/只读协议不符/)).toBeVisible();
  await expect(title(page,'同样本对照 · 30 分钟')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('shadow offline import stays local and removes the previous result on a rejected file',async({page})=>{
  const {errors,calls}=await setup(page);
  await go(page,'?view=offline');
  const file=page.getByLabel('选择离线报告');
  await file.setInputFiles(process.env.QUANT_TEST_SHADOW_REPORT || upload(offline));
  await expect(title(page,'离线同样本对照')).toBeVisible();
  await expect(page.getByText(/逐笔 L2/)).toBeVisible();
  await expect(page.getByText(/9,?487/).first()).toBeVisible();
  await fits(page);
  await capture(page,'offline');
  await file.setInputFiles(upload({...offline,autoPromote:true}));
  await expect(page.getByText(/离线报告格式/)).toBeVisible();
  await expect(title(page,'离线同样本对照')).toHaveCount(0);
  expect(calls.filter(c=>c.path.startsWith('research/'))).toEqual([]);
  expect(errors).toEqual([]);
});

test('shadow offline compares retained entries, non-flat pairs, known funding and holdout at each horizon',async({page})=>{
  const {errors,calls}=await setup(page);
  const path=process.env.QUANT_TEST_SHADOW_REPORT;
  const report=path?JSON.parse(readFileSync(path,'utf8')):detailedReport();
  const fmt=(v,digits=3)=>v===null?'—':v.toLocaleString('zh-CN',{maximumFractionDigits:digits});
  await go(page,'?view=offline');
  const file=page.getByLabel('选择离线报告');
  await file.setInputFiles(path || upload(report));
  const retention=page.locator('section').filter({has:title(page,'保留开仓机会与方向对照')});
  const range=page.getByLabel('对照范围');
  const value=label=>retention.getByText(label,{exact:true}).locator('..').locator('dd');
  const compare=async g=>{
    await expect(value('仅换向净变化')).toHaveText(fmt(g.sideOnly.deltaMeanBps)+' bps');
    await expect(value('非空仓配对')).toHaveText(fmt(g.nonFlat.paired));
    await expect(value('数学空仓占比')).toHaveText(fmt(g.flat/g.paired*100,2)+'%');
    await expect(value('改善 / 变差')).toHaveText(fmt(g.sideOnly.improved)+' / '+fmt(g.sideOnly.worsened));
    const nonFlat=page.getByRole('row').filter({hasText:'仅非空仓'});
    await expect(nonFlat).toContainText(fmt(g.nonFlat.programMeanBps));
    await expect(nonFlat).toContainText(fmt(g.nonFlat.mathMeanBps));
    await expect(nonFlat).toContainText(fmt(g.nonFlat.stressMeanBps));
    const zero=page.getByRole('row').filter({hasText:'零资金费假设'});
    await expect(zero).toContainText(fmt(g.noSettlementScenario.sideOnly.deltaMeanBps)+' bps');
    await expect(zero).toContainText(fmt(g.noSettlementScenario.paired));
  };
  await expect(title(page,'V1 A 连续账户基准')).toBeVisible();
  await expect(button(page,'30 min')).toHaveAttribute('aria-pressed','true');
  await compare(report.byGroup.ALL);
  await expect(page.getByText('资金费未知',{exact:true}).locator('..').locator('dd')).toHaveText(fmt(report.byGroup.ALL.unknownFunding));
  await expect(page.getByText('价格缺失',{exact:true}).locator('..').locator('dd')).toHaveText(fmt(report.byGroup.ALL.missingPrice));
  await range.selectOption('outOfSample');
  await compare(report.horizons[30].byPeriod.outOfSample);
  await button(page,'60 min').click();
  await compare(report.horizons[60].byPeriod.outOfSample);
  await range.selectOption('ALL');
  await button(page,'15 min').click();
  await compare(report.horizons[15].byGroup.ALL);
  await range.selectOption('LOW_LIQUIDITY');
  await expect(value('仅换向净变化')).toHaveText('—');
  await expect(value('数学空仓占比')).toHaveText('—');
  await range.selectOption('ALL');
  await button(page,'30 min').click();
  await page.setViewportSize({width:375,height:812});
  await fits(page);
  await button(page,'切换到英文').click();
  await expect(title(page,'Direction comparison with all entries retained')).toBeVisible();
  await expect(title(page,'Funding coverage and scenarios')).toBeVisible();
  await expect(title(page,'Training, validation and out-of-sample results')).toBeVisible();
  const english=page.locator('section').filter({has:title(page,'Direction comparison with all entries retained')});
  await expect(english.getByText('Short Position',{exact:true})).toHaveCount(0);
  await expect(english.getByText('No open position',{exact:true}).locator('..').locator('dd')).toHaveText(fmt(report.byGroup.ALL.flat));
  await fits(page);
  await title(page,'Direction comparison with all entries retained').evaluate(el=>el.scrollIntoView({behavior:'instant',block:'start'}));
  await expect(page.getByText('Flat share of model calls',{exact:true})).toBeInViewport();
  await capture(page,'offline-mobile');
  expect(calls.filter(c=>c.path.startsWith('research/'))).toEqual([]);
  expect(errors).toEqual([]);
});

test('shadow late opinions, delayed forecasts and modeled zero funding are explicit and do not score online',async({page})=>{
  const data=structuredClone(live);
  const r=data.rows[0];
  r.generatedAt='2026-01-06T10:01:12.000000001Z';
  r.ai.generatedAt=r.generatedAt;
  r.flow.quality.fundingAssumption='MODELED_ZERO_FUNDING';
  r.flow.quality['funding-rate']='STALE';
  r.flow.fundingRate=null;
  r.flow.nextFundingAt=null;
  r.comparisons[1].mathBps=98765;
  r.comparisons[1].aiBps=87654;
  data.summary={...data.summary,mathScored:0,paired:0,aiScored:0,disagreements:0,programMeanBps:null,mathMeanBps:null,aiMeanBps:null};
  const {errors}=await setup(page,data);
  await go(page);
  await expect(page.getByText(/此预测为事后研究/)).toBeVisible();
  await expect(page.getByText(/无可用费率，本次按零资金费假设/)).toBeVisible();
  await expect(page.getByText('迟到',{exact:true}).first()).toBeVisible();
  await expect(page.getByText(row.ai.reason)).toHaveCount(0);
  await expect(page.getByText(/98,?765|87,?654/)).toHaveCount(0);
  await button(page,'AI 异议').click();
  await expect(page.getByText('当前范围暂无影子信号。')).toBeVisible();
  await tab(page,'样本对照');
  await expect(page.getByText(/按零资金费建模的信号/)).toBeVisible();
  await expect(page.getByText(/98,?765|87,?654/)).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('shadow English mobile labels keep the read-only controls and fit the viewport',async({page})=>{
  await page.setViewportSize({width:390,height:844});
  const {errors}=await setup(page);
  await go(page);
  await button(page,'切换到英文').click();
  await expect(title(page,'Shadow research')).toBeVisible();
  await expect(title(page,'Conditional probabilities · 30 min')).toBeVisible();
  await expect(page.getByText('No open position',{exact:true}).first()).toBeVisible();
  await fits(page);
  await page.getByRole('link',{name:'Portfolio risk',exact:true}).click();
  await expect(title(page,'Hypothetical portfolio risk')).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});
