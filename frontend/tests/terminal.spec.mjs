import { expect, test } from '@playwright/test';
import { join,resolve } from 'node:path';
import { existsSync, readFileSync } from 'node:fs';
import { report as fixture } from './labFixture.mjs';
import { analytics, decisions, decisionId, radar, replay, symbol } from './fixtures.mjs';

const site = 'https://terminal.test';
const dist = resolve(process.env.QUANT_TEST_DIST || 'dist');
const owner = 'test-user';
const session = mode=>({authenticated:true,username:owner,role:'USER',token:mode==='LIVE'?'peer.fixture-LIVE':'fixture-DEMO'});
const status = mode=>({
  username:owner,mode,engine:mode==='LIVE'?'DEGRADED':'READY',paired:true,bound:true,alerts:[],
  running:mode==='DEMO'?3:5,holding:mode==='DEMO'?1:4,pending:mode==='DEMO'?1:7,
});

async function setup(page,{paired=true,authorized=false,peer,failRadar=false,expired=new Set(),sessionFailure={}}={}) {
  const calls = [], errors = [];
  page.on('pageerror',e=>errors.push(e.message));
  // Local assets, simulated prices, separate fake sessions. No request ever falls through.
  await page.context().route('**/*',async route=>{
    const request = route.request();
    const {origin,pathname,searchParams} = new URL(request.url());
    if (origin!==site) { errors.push('Unexpected external request '+origin); return route.abort(); }
    if (pathname==='/' || /^\/(?:assets\/[\w.-]+|favicon\.svg)$/.test(pathname)) {
      const path = join(dist,pathname==='/'?'index.html':pathname);
      if (existsSync(path)) return route.fulfill({path});
      errors.push('Missing build asset');
      return route.abort();
    }
    const match = pathname.match(/^\/api\/(peer\/)?quant\/(.+)$/);
    if (!match) { errors.push('Unexpected URL '+pathname); return route.abort(); }
    const [,other,path] = match;
    const mode = other?'LIVE':'DEMO';
    const headers = request.headers();
    const pinned = headers['x-quant-environment'];
    if (pinned && pinned!==mode) errors.push('Cross-environment header');
    if (path==='auth/registration-config') return route.fulfill({json:{registrationEnabled:false}});
    if (headers.authorization!=='Bearer '+session(mode).token) errors.push('Cross-session request');
    calls.push({mode,path,method:request.method(),pinned,symbol:searchParams.get('symbol'),stage:searchParams.get('stage')});
    const send = (json,http=200,header=mode)=>route.fulfill({json,status:http,headers:{'X-Quant-Environment':header}});
    if (path==='auth/peer-session') {
      if (other || pinned!=='DEMO' || request.method()!=='POST' || request.postData()) errors.push('invalid delegation');
      if (peer==='wrong-login') return send(session('LIVE'),200,'LIVE');
      if (peer==='unlinked') return send({authenticated:false},403);
      return send(session('LIVE'));
    }
    if (path==='auth/logout') return send({});
    if (request.method()!=='GET') { errors.push('Unexpected mutation '+path); return route.abort(); }
    if (expired.has(mode)) return send({},401);
    if (path==='auth/session' && sessionFailure[mode]) {
      return sessionFailure[mode]==='503'?send({},503):send(session(mode),200,other?'DEMO':'LIVE');
    }
    if (path==='auth/session') return send(session(mode));
    if (path==='terminal') {
      if (other && peer==='risk') return send({...status(mode),engine:'EMERGENCY_STOP',alerts:[
        'EMERGENCY_STOP','PROTECTION_ATTENTION','PROTECTION_UNVERIFIED','UNKNOWN_ORDER','UNMANAGED','AGENT_ERROR']});
      if (other && peer==='stale') return send({...status(mode),alerts:['PROTECTION_STALE']});
      if (other && peer==='unchecked') return send({...status(mode),alerts:['PROTECTION_UNKNOWN']});
      if (other && peer==='unreachable') return send({},503);
      if (other && peer==='misroute') return send(status('DEMO'),200,'DEMO');
      if (other && peer==='wrong-user') return send({...status(mode),username:'different-owner'});
      if (!other && peer==='blocked') return send({...status(mode),engine:'BLOCKED'});
      return send({...status(mode),paired});
    }
    if (path==='system/runtime-status') return send({tradingMode:mode,okxRest:'CONNECTED',tradingEngine:'READY',
      publicWebSocket:'CONNECTED',privateWebSocket:'CONNECTED',strategyEngine:'AUTO_RUNNING'});
    if (path==='research/radar') return failRadar?send({},503):send(radar);
    if (path==='research/replay') return send(replay);
    if (path==='research/decisions') return send({...decisions,events:decisions.events.filter(e=>
      (!searchParams.get('symbol') || e.symbol===searchParams.get('symbol')) &&
      (!searchParams.get('stage') || e.stage===searchParams.get('stage')))});
    if (path==='research/analytics') return send(analytics);
    if (path==='fund/config') return send({version:1,capital:8000,minLeverage:1,maxLeverage:3,
      trade:{percent:1,amount:null},daily:{percent:3,amount:null},drawdown:{percent:10,amount:null}});
    if (path==='fund/status') return send({mode:'PAPER',ordersEnabled:false,exam:'BLOCKED',brake:null,reviewRequested:false});
    errors.push('Unexpected path '+path);
    return send({},404);
  });
  await page.addInitScript(({owner,authorized})=>{
    if (sessionStorage.getItem('fixture-loaded')) return;
    sessionStorage.setItem('fixture-loaded','yes');
    localStorage.setItem('quant.auth.user',owner);
    localStorage.setItem('quant.auth.role','USER');
    localStorage.setItem('quant.auth.token','fixture-DEMO');
    localStorage.setItem('quant.auth.sessionId','primary-login-id');
    if (authorized) {
      sessionStorage.setItem('quant.peer.auth.sessionId','primary-login-id');
      sessionStorage.setItem('quant.peer.auth.user',owner);
      sessionStorage.setItem('quant.peer.auth.token','peer.fixture-LIVE');
      sessionStorage.setItem('quant.peer.expectedMode','LIVE');
    }
  },{owner,authorized});
  return {calls,errors};
}
const button = (p,name)=>typeof name==='string'?p.getByRole('button',{name,exact:true}):p.getByRole('button').filter({hasText:name});
const heading = (p,name)=>p.getByRole('heading',{name,exact:true});
const visit = (p,path)=>p.goto(site+'/#/'+path);
const assertFits = async page=>{
  await expect.poll(()=>page.evaluate(()=>document.documentElement.scrollWidth-window.innerWidth)).toBeLessThanOrEqual(1);
};
async function capture(page,name){
  if (process.env.QUANT_TEST_SCREENSHOTS) {
    await page.evaluate(()=>document.fonts.ready);
    await page.screenshot({path:join(process.env.QUANT_TEST_SCREENSHOTS,name+'.png'),animations:'disabled'});
  }
}

test('both engines active with open positions and orders, switch the current tab both ways without operational calls',async({page})=>{
  const {calls,errors} = await setup(page);
  await visit(page,'decisions?symbol='+symbol);
  await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
  await button(page,/实盘.*待连接/).click();
  await expect(page.getByLabel('目标盘登录密码')).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  await expect(button(page,/模拟盘.*3 运行 · 1 持仓/)).toBeVisible();
  await expect(page).toHaveURL(site+'/#/decisions');
  await expect(page.getByText('MAX_RISK')).toBeVisible();
  expect(calls.some(c=>c.mode==='LIVE' && c.path==='research/decisions' && !c.symbol && c.pinned==='LIVE')).toBe(true);
  await button(page,/模拟盘.*运行/).focus();
  await expect(page.getByRole('tooltip')).toContainText('待处理 1');
  await button(page,/模拟盘.*运行/).click();
  await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
  await expect(button(page,/实盘.*5 运行 · 4 持仓/)).toBeVisible();
  await expect(button(page,/实盘.*5 运行/)).toHaveAttribute('aria-description',/运行异常.*待处理 7/);
  expect(calls.filter(c=>c.method!=='GET').map(c=>c.path)).toEqual(['auth/peer-session']);
  expect(errors).toEqual([]);
});

for (const peer of ['misroute','unreachable','wrong-user','wrong-login','unlinked']) test('failed switch stays on the active account · '+peer,async({page})=>{
  const {calls,errors} = await setup(page,{peer});
  await visit(page,'decisions');
  await button(page,/实盘.*待连接/).click();
  await expect(page.getByRole('alert')).toContainText('仍在原盘');
  await expect(page.getByLabel('目标盘登录密码')).toHaveCount(0);
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
  expect(calls.filter(c=>c.mode==='LIVE').every(c=>c.path==='terminal')).toBe(true);
  expect(await page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.user'))).toBeNull();
  expect(errors).toEqual([]);
});

test('unpaired terminal shows configuration status and never sends credentials',async({page})=>{
  const {calls,errors} = await setup(page,{paired:false});
  await visit(page,'decisions');
  await button(page,/实盘.*未接入/).click();
  await expect(page.getByText(/当前服务未启用双盘/)).toBeVisible();
  await expect(page.getByLabel('目标盘登录密码')).toHaveCount(0);
  expect(calls.every(c=>c.mode==='DEMO' && c.method==='GET')).toBe(true);
  expect(errors).toEqual([]);
});

test('radar, decision detail, sources, chart cutoff and attribution, performance',async({page})=>{
  const {calls,errors} = await setup(page,{authorized:true});
  await visit(page,'radar');
  await expect(heading(page,'市场雷达')).toBeVisible();
  await expect(page.getByLabel('买卖深度热力图').locator('canvas').first()).toBeVisible();
  await capture(page,'radar-desktop');
  await assertFits(page);
  await button(page,'ETH').click();
  await expect(heading(page,'ETH-USDT-SWAP')).toBeVisible();
  await page.getByLabel('搜索合约').fill('btc');
  await expect(heading(page,symbol)).toBeVisible();
  await page.getByRole('link',{name:'查看决策记录'}).click();
  await expect(page.getByRole('link',{name:'BTC'}).first()).toBeVisible();
  await expect(page.getByText('MAX_RISK')).toHaveCount(0);
  await page.getByRole('link',{name:'BTC'}).first().click();
  await expect(page.getByText(/所选事件 #3 暂无报告/)).toBeVisible();
  await expect(page.getByRole('link',{name:/报告 #1/})).toBeVisible();
  await expect(heading(page,'分析师意见')).toBeVisible();
  await expect(page.getByText('最强反方理由')).toBeVisible();
  await expect(page.getByText('失效条件')).toBeVisible();
  await expect(page.getByText('价格突破仍有效')).toBeVisible();
  await expect(page.getByText(/独立来源 0 个/)).toBeVisible();
  await expect(page.locator('a[href^="javascript:"]')).toHaveCount(0);
  await page.getByText('查看传播路径').click();
  await expect(page.getByRole('link',{name:'示例引述'})).toHaveAttribute('rel',/noreferrer/);
  await heading(page,'分析师意见').scrollIntoViewIfNeeded();
  await capture(page,'evidence-desktop');
  await page.getByRole('link',{name:'交易复盘',exact:true}).last().click();
  await expect(page).toHaveURL(site+'/#/replay?decisionId='+decisionId);
  await expect(page.getByText(/共 150 根/)).toBeVisible();
  await expect(page.getByLabel('价格K线及成交量').locator('canvas').first()).toBeVisible();
  await capture(page,'replay-desktop');
  await button(page,'仅当时可见').click();
  await expect(page.getByText(/共 90 根/)).toBeVisible();
  await expect(page.getByText('215 / 287')).toHaveCount(0);
  await expect(heading(page,'分析师意见')).toHaveCount(0);
  await expect(page.getByText('价格突破仍有效')).toHaveCount(0);
  await expect(page.getByText(/决策时间线/)).toHaveCount(0);
  await expect(page.getByText(/已成交/)).toHaveCount(0);
  await expect(page.getByLabel('选择决策').locator('option').first()).not.toContainText('成交');
  await button(page,'含事后行情').click();
  await expect(page.getByText('215 / 287')).toBeVisible();
  await expect(page.getByText(/最近整分收盘/)).toBeVisible();
  await page.getByRole('link',{name:'绩效分析'}).click();
  await expect(heading(page,'不利滑点分布')).toBeVisible();
  await expect(page.getByText('215 / 287')).toBeVisible();
  await capture(page,'analytics-desktop');
  await button(page,'切换到英文').click();
  await expect(heading(page,'Performance')).toBeVisible();
  await assertFits(page);
  expect(calls.every(c=>c.method==='GET')).toBe(true);
  expect(errors).toEqual([]);
});

test('stage and symbol filters and the empty state have explicit scopes',async({page})=>{
  const {errors} = await setup(page);
  await visit(page,'decisions');
  await page.getByLabel('事件阶段').selectOption('REJECTED');
  await page.getByPlaceholder('全部合约或输入 BTC').fill('eth');
  await button(page,'筛选').click();
  await expect(page.getByText('MAX_RISK')).toBeVisible();
  await expect(page.getByRole('link',{name:'BTC'})).toHaveCount(0);
  await page.getByPlaceholder('全部合约或输入 BTC').fill('btc');
  await button(page,'筛选').click();
  await expect(page.getByText('当前范围暂无决策记录')).toBeVisible();
  expect(errors).toEqual([]);
});

test('peer health unknown and failed data request do not masquerade as healthy', async({page})=>{
  const {errors} = await setup(page,{authorized:true,peer:'unreachable',failRadar:true});
  await visit(page,'radar');
  await expect(button(page,/实盘.*状态未知/)).toBeVisible();
  await expect(page.getByText(/数据读取失败/)).toBeVisible();
  expect(errors).toEqual([]);
});

test('small screen navigation stays usable with an active peer in both languages',async({page})=>{
  const {errors} = await setup(page,{authorized:true});
  await page.setViewportSize({width:360,height:800});
  await visit(page,'radar');
  await expect(button(page,/实盘.*5 运行/)).toBeVisible();
  await expect(page.getByLabel('买卖深度热力图').locator('canvas').first()).toBeVisible();
  await assertFits(page);
  await capture(page,'radar-mobile');
  await button(page,'更多').click();
  await button(page,'交易复盘').click();
  await expect(page.getByText(/共 150 根/)).toBeVisible();
  await assertFits(page);
  await capture(page,'replay-mobile');
  await button(page,'切换到英文').click();
  await expect(button(page,/Live.*5 active/)).toBeVisible();
  await assertFits(page);
  expect(errors).toEqual([]);
});

test('effective peer alerts remain visible with ready connections and allow switching',async ({page})=>{
  const {calls,errors}=await setup(page,{authorized:true,peer:'risk'});
  await visit(page,'radar');
  const peer=button(page,/实盘.*紧急停止/);
  await expect(peer).toBeVisible();
  await expect(page.getByText('运行正常',{exact:true})).toBeVisible();
  await expect(peer).toContainText('5 运行 · 4 持仓');
  await peer.hover();
  const modal=page.getByRole('tooltip');
  for (const label of ['保护异常','保护待核实','订单待核对','未接管持仓','Agent 异常','本地记录']) await expect(modal).toContainText(label);
  await expect(modal).not.toContainText('运行正常');
  expect((await modal.innerText()).match(/紧急停止/g)).toHaveLength(1);
  await expect(peer).not.toHaveAttribute('title');
  await peer.click();
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  await expect(button(page,'实盘')).toHaveAttribute('aria-description', /紧急停止/);
  await expect(page.getByText('运行正常',{exact:true})).toHaveCount(0);
  await button(page,'运行状态').click();
  await expect(page.locator('#runtime-status-detail')).toContainText('保护异常');
  await expect(page.locator('#runtime-status-detail')).toContainText('Agent 异常');
  expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
  expect(errors).toEqual([]);
});

test('cross-tab logout clears secondary credentials even in a tab still viewing the primary', async ({page,context})=>{
  const {errors}=await setup(page,{authorized:true});
  await visit(page,'radar');
  await expect(button(page,/实盘.*5 运行/)).toBeVisible();
  const second=await context.newPage();
  await visit(second,'radar');
  await expect(button(second,'模拟盘')).toBeVisible();
  await button(second,/test-user/).click();
  const invalidated=page.waitForEvent('domcontentloaded');
  await button(second,'退出登录').click();
  await invalidated;
  await expect.poll(()=>page.evaluate(()=>localStorage.getItem('quant.auth.token'))).toBeNull();
  await expect.poll(()=>page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.token'))).toBeNull();
  expect(await page.evaluate(()=>sessionStorage.getItem('quant.peer.expectedMode'))).toBeNull();
  expect(errors).toEqual([]);
});

test('old forms never pick up a replacement primary token before the storage event', async ({page})=>{
  const {calls}=await setup(page,{authorized:true});
  await visit(page,'fund');
  await page.locator('input[inputmode=decimal]').first().fill('8300');
  const save=button(page,'保存基金参数');
  await expect(save).toBeEnabled();
  const refreshed = page.waitForEvent('domcontentloaded');
  await save.evaluate(el=>{
    localStorage.setItem('quant.auth.token','different-session');
    el.click();
  });
  await refreshed;
  await expect.poll(()=>page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.token'))).toBeNull();
  expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
});

test('a peer session expiry keeps the primary login and reloads its tab without trading',async({page})=>{
  const expired=new Set();
  const {calls,errors}=await setup(page,{authorized:true,expired});
  await visit(page,'radar');
  await button(page,/实盘.*5 运行/).click();
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  expired.add('LIVE');
  await page.reload();
  await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
  expect(await page.evaluate(()=>!!localStorage.getItem('quant.auth.token'))).toBe(true);
  expect(await page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.token'))).toBeNull();
  expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
  expect(errors).toEqual([]);
});

test('a different primary login generation revokes the old peer even for the same username',async({page})=>{
  const {calls}=await setup(page,{authorized:true});
  await visit(page,'radar');
  await expect(button(page,/实盘.*5 运行/)).toBeVisible();
  await page.evaluate(()=>localStorage.setItem('quant.auth.sessionId','replacement-login'));
  await page.reload();
  await expect(button(page,/实盘.*待连接/)).toBeVisible();
  expect(await page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.token'))).toBeNull();
  expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
});

test('old independently logged in LIVE sessions cannot be reused by the main terminal',async ({page})=>{
  const {calls}=await setup(page,{authorized:true});
  await visit(page,'radar');
  await expect(button(page,'模拟盘')).toBeVisible();
  await page.evaluate(()=>{
    sessionStorage.setItem('quant.peer.auth.token','legacy-live');
    sessionStorage.setItem('quant.terminal.endpoint','peer');
  });
  calls.length=0;
  await page.reload();
  await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
  expect(await page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.token'))).toBeNull();
  expect(calls.filter(c=>c.mode==='LIVE')).toEqual([]);
});

test('an expired primary bearer in another tab also revokes the linked peer',async ({page,context})=>{
  const expired=new Set();
  const {errors,calls}=await setup(page,{authorized:true,expired});
  await visit(page,'radar');
  await button(page,/实盘.*5 运行/).click();
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  expired.add('DEMO');
  const other=await context.newPage();
  await visit(other,'radar');
  await expect.poll(()=>page.evaluate(()=>localStorage.getItem('quant.auth.token'))).toBeNull();
  await expect.poll(()=>page.evaluate(()=>sessionStorage.getItem('quant.peer.auth.token'))).toBeNull();
  await expect(button(page,'实盘')).toHaveCount(0);
  await expect.poll(()=>page.evaluate(()=>sessionStorage.getItem('quant.terminal.endpoint'))).toBeNull();
  expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
  expect(errors).toEqual([]);
});

test('explicit logout from the peer revokes both scoped sessions',async ({page})=>{
  const {calls,errors}=await setup(page,{authorized:true});
  await visit(page,'radar');
  await button(page,/实盘.*5 运行/).click();
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  await button(page,/test-user/).click();
  const reloaded=page.waitForEvent('domcontentloaded');
  await button(page,'退出登录').click();
  await reloaded;
  expect(calls.filter(c=>c.path==='auth/logout' && c.method==='POST').map(c=>c.mode).sort()).toEqual(['DEMO','LIVE']);
  expect(await page.evaluate(()=>!!localStorage.getItem('quant.auth.token') || !!sessionStorage.getItem('quant.peer.auth.token'))).toBe(false);
  expect(errors).toEqual([]);
});

for (const problem of ['503','misroute']) test('failed session validation cannot log out the healthy engine · '+problem,async ({page})=>{
  const sessionFailure={};
  const {calls,errors}=await setup(page,{authorized:true,sessionFailure});
  await visit(page,'radar');
  await button(page,/实盘.*5 运行/).click();
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  sessionFailure.LIVE=problem;
  await page.reload();
  await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
  expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
  expect(await page.evaluate(()=>!!localStorage.getItem('quant.auth.token'))).toBe(true);
  expect(errors).toEqual([]);
});

test('frozen report stays in browser and fails closed on mismatched trade counts',async({page})=>{
  const {calls,errors}=await setup(page);
  await visit(page,'fund');
  const file=page.locator('input[type=file]');
  const path=process.env.QUANT_TEST_LAB_REPORT;
  const data=path ? JSON.parse(readFileSync(path,'utf8')) : fixture;
  const buffer = value=>({name:'lab.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(value))});
  await file.setInputFiles(path || buffer(data));
  await expect(heading(page,'固定机会方向对照')).toBeVisible();
  const check=data.audit.reproduction;
  await expect(page.getByText('基准逐笔匹配 '+[check.rolling,check.stress,check.recent].map(k=>k.matched).join(' / '),
    {exact:false})).toBeVisible();
  await expect(page.getByText('研究专用 · 禁止下单',{exact:true})).toBeVisible();
  await expect(heading(page,'连续账户回放')).toBeVisible();
  await button(page,'验证期').click();
  const invalid=structuredClone(data);
  invalid.audit.reproduction.stress.matched+=1;
  await file.setInputFiles(buffer(invalid));
  await expect(page.getByText(/请选择格式有效/)).toBeVisible();
  await expect(heading(page,'固定机会方向对照')).toHaveCount(0);
  expect(calls.every(c=>c.method==='GET')).toBe(true);
  expect(errors).toEqual([]);
});


for (const [peer, warning] of [['stale', '保护核验过期'], ['unchecked', '保护状态未知']])
  test('peer position protection freshness is visible without switching · ' + peer, async ({page}) => {
    await page.setViewportSize({width:375,height:800});
    const {calls,errors}=await setup(page,{authorized:true,peer});
    await visit(page,'radar');
    const other=button(page,/实盘.*5 运行/);
    await other.focus();
    await expect(page.getByRole('tooltip')).toContainText(warning);
    await expect(other).toContainText('5 运行 · 4 持仓');
    await assertFits(page);
    expect(calls.filter(c=>c.method!=='GET')).toEqual([]);
    expect(errors).toEqual([]);
  });

test('blocked desktop and mobile switch has a single risk status and no confirmation', async ({page})=>{
  const {calls,errors}=await setup(page,{peer:'blocked'});
  await visit(page,'radar');
  for (const width of [1440,375]) {
    await page.setViewportSize({width,height:840});
    await expect(button(page,'模拟盘')).toHaveAttribute('aria-pressed','true');
    await expect(button(page,'模拟盘')).toHaveText('模拟盘');
    await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','false');
    await expect(page.getByText('已拦截',{exact:true})).toHaveCount(1);
    await assertFits(page);
    await capture(page,'compact-'+width);
  }
  await button(page,'实盘').click();
  await expect(button(page,'实盘')).toHaveAttribute('aria-pressed','true');
  await capture(page,'compact-live');
  expect(calls.some(c=>c.path==='auth/login')).toBe(false);
  expect(errors).toEqual([]);
});
