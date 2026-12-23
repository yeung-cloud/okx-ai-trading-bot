import { expect, test } from '@playwright/test';
import { existsSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { decisionId, decisions, replay, symbol } from './fixtures.mjs';

const site = 'https://latency.test';
const dist = resolve(process.env.QUANT_TEST_DIST || 'dist');
const asOf = '2026-12-18T15:00:02.221Z';
const trace = {
  decisionId, signalId: 'signal-17', agentId: 82, venue: 'DEMO', symbol,
  cause: 'BOOK', status: 'FILLED', reason: null, source: 'DEMO',
  stages: {signal_submit: 19.125, queue_wait: 0, risk_local: 3, ack: 35.5, first_fill: 185, ai_research: 700},
  timestamps: {localReceivedAt: '2026-12-18T15:00:00.007Z', signalDetectedAt: '2026-12-18T15:00:00.009Z',
    orderSubmittedAt: '2026-12-18T15:00:00.028Z', exchangeAcknowledgedAt: '2026-12-18T15:00:00.064Z',
    firstFillAt: '2026-12-18T15:00:00.213Z', finalFillAt: '2026-12-18T15:00:01.208Z'},
  expectedBps: 1, actualBps: -0.75,
};
const report = {
  venue: 'DEMO', source: 'DEMO', windowSize: 100, asOf,
  marketAt: '2026-12-18T15:00:02.207Z', marketDelayMs: 14, clockOffsetMs: -4, clockUncertaintyMs: 0,
  engine: 'READY', market: 'HEALTHY', protection: 'DEGRADED', research: 'ACTIVE', blockedMarkets: 1,
  phases: {
    signal_submit: {count: 10, p50: 18, p90: 48, p95: 77, p99: 77, max: 77, mean: 29.4, timeouts: 1,
      distribution: [0, 0, 1, 4, 4, 1, 0, 0, 0, 0]},
    ack: {count: 100, p50: 23, p90: 88, p95: 145, p99: 772, max: 1234.56, mean: 74.12, timeouts: 3,
      distribution: [0, 1, 1, 30, 50, 10, 4, 2, 1, 1]},
  },
  counters: {expired: 8, missed: 1, duplicate_signals: 0, duplicate_orders: 0, risk_rejected: 5,
    stale: 12, timeout: 3, overload: 0, unknown_order: 2, missed_schedule: 0},
  queues: [{name: 'events', size: 17, capacity: 20, active: 2}],
  slippage: {pairs: 5, expectedBps: 1, actualBps: 1.85, gapBps: 0.85},
  traces: [trace, {...trace, signalId: 'signal-18', symbol: 'ETH-USDT-SWAP', decisionId: 'unrelated',
    source: 'SIMULATED', status: 'REJECTED', reason: 'RISK_LIMIT', stages: {risk_local: 5}, actualBps: null}],
};

async function setup(page, data = report, venue = 'DEMO', replayData = replay) {
  const errors = [], requested = [];
  let failed = false;
  page.on('pageerror', error => errors.push(error.message));
  await page.context().route('**/*', async route => {
    const req = route.request();
    const {origin, pathname, searchParams} = new URL(req.url());
    const deny = () => { errors.push(req.method() + ' ' + pathname); return route.abort(); };
    if (origin !== site || req.method() !== 'GET') return deny();
    if (pathname === '/' || /^\/(?:assets\/[\w.-]+|favicon\.svg)$/.test(pathname)) {
      const path = join(dist, pathname === '/' ? 'index.html' : pathname);
      return existsSync(path) ? route.fulfill({path}) : deny();
    }
    const auth = req.headers().authorization;
    const mode = req.headers()['x-quant-environment'];
    if (auth !== 'Bearer test-demo' || (mode && mode !== venue)) return deny();
    const send = (json, status = 200) => route.fulfill({json, status, headers: {'X-Quant-Environment': venue}});
    switch (pathname) {
      case '/api/quant/auth/session':
        return send({authenticated: true, username: 'demo-reader', token: 'test-demo', role: 'USER'});
      case '/api/quant/terminal':
        return send({username: 'demo-reader', mode: venue, paired: false, bound: true,
          engine: 'READY', running: 1, holding: 0, pending: 0, alerts: []});
      case '/api/quant/system/runtime-status':
        return send({tradingMode: venue, okxRest: 'CONNECTED', tradingEngine: 'READY',
          publicWebSocket: 'CONNECTED', privateWebSocket: 'CONNECTED', strategyEngine: 'AUTO_RUNNING'});
      case '/api/quant/research/decisions': return send(decisions);
      case '/api/quant/research/replay': return send(replayData);
      case '/api/quant/research/latency':
        requested.push(searchParams.get('decisionId'));
        if (mode !== venue) return deny();
        return failed ? send({}, 503) : send(data);
      default: return deny();
    }
  });
  await page.addInitScript(() => {
    localStorage.setItem('quant.auth.user', 'demo-reader');
    localStorage.setItem('quant.auth.token', 'test-demo');
    localStorage.setItem('quant.auth.sessionId', 'latency-session');
  });
  return {errors, requested, fail: () => { failed = true; }};
}

const button = (page, name) => page.getByRole('button', {name, exact: true});
const fits = page => expect.poll(() => page.evaluate(() =>
  document.documentElement.scrollWidth - window.innerWidth)).toBeLessThanOrEqual(1);
async function capture(page, name) {
  if (process.env.QUANT_TEST_SCREENSHOTS) {
    await page.screenshot({path: join(process.env.QUANT_TEST_SCREENSHOTS, name + '.png'), animations: 'disabled'});
  }
}

test('monitor scopes real observations, changes histogram and retains the last snapshot after a failed refresh', async ({page}) => {
  const {errors, requested, fail} = await setup(page);
  await page.goto(site + '/#/latency');
  await expect(page.getByRole('heading', {name: '交易性能监控'})).toBeVisible();
  await expect(page.getByText('模拟盘观测').first()).toBeVisible();
  await expect(page.getByText('14 ms', {exact: true})).toBeVisible();
  await expect(page.getByText('降级', {exact: true})).toBeVisible();
  await expect(page.getByText('+0.85 bps', {exact: true})).toBeVisible();
  await expect(page.getByText('未知订单', {exact: true})).toBeVisible();
  await expect(page.getByText('events', {exact: true})).toBeVisible();
  const histogram = page.getByRole('figure', {name: '耗时分布'});
  await expect(histogram).toContainText('77 ms');
  await page.getByLabel('统计阶段').selectOption('ack');
  await expect(histogram).toContainText('772 ms');
  await expect(histogram).toContainText('1,234.56 ms');
  await expect(histogram).toContainText('>1000');
  await fits(page);
  await capture(page, 'latency-monitor');
  await button(page, '暂停刷新').click();
  await expect(button(page, '恢复刷新')).toBeVisible();
  await expect(button(page, '刷新')).toBeEnabled();
  expect(requested).toEqual([null]);
  fail();
  await button(page, '刷新').click();
  await expect(page.getByText(/数据读取失败/)).toBeVisible();
  await expect(histogram).toContainText('772 ms');
  expect(requested.every(value => value === null)).toBe(true);
  expect(errors).toEqual([]);
});

test('pending fill reconciliation retains step times without showing unconfirmed slippage', async ({page}) => {
  const {errors} = await setup(page, report, 'DEMO', {...replay, fillsPending: true, executions: []});
  await page.goto(site + '/#/replay?decisionId=' + decisionId);
  await button(page, '毫秒级时间轴').click();
  const timeline = page.getByRole('region', {name: '毫秒级时间轴'});
  await expect(timeline).toContainText('35.5 ms');
  await expect(timeline).not.toContainText('-0.75 bps');
  await expect(timeline).not.toContainText('-1.75 bps');
  expect(errors).toEqual([]);
});

test('a trade links to an exact replay and historical lock hides and stops all timing details', async ({page}) => {
  const {errors, requested} = await setup(page);
  await page.goto(site + '/#/latency');
  await page.getByText(symbol, {exact: true}).first().click();
  await expect(page.getByText('最长步骤', {exact: true})).toBeVisible();
  await expect(page.getByText('-1.75 bps', {exact: true})).toBeVisible();
  await expect(page.getByText('2026-12-18 15:00:00.007', {exact: true}).last()).toBeVisible();
  await page.getByRole('link', {name: '查看交易复盘'}).click();
  await expect(page).toHaveURL(site + '/#/replay?decisionId=' + decisionId);
  const toggle = button(page, '毫秒级时间轴');
  await expect(toggle).toHaveAttribute('aria-expanded', 'false');
  await button(page, '仅当时可见').click();
  await expect(toggle).toHaveCount(0);
  expect(requested).not.toContain(decisionId);
  await button(page, '含事后行情').click();
  await toggle.click();
  const timeline = page.getByRole('region', {name: '毫秒级时间轴'});
  await expect(timeline).toContainText('signal-17');
  await expect(timeline).not.toContainText('signal-18');
  await expect(timeline).toContainText('15:00:01.208');
  await expect(timeline.getByText('提交至完整成交回报').locator('..')).toContainText('—');
  await expect(timeline).toContainText('35.5 ms');
  await expect(timeline).toContainText('最长步骤');
  await expect(timeline).toContainText('RTT');
  await expect(timeline).not.toContainText('1,180 ms');
  await timeline.scrollIntoViewIfNeeded();
  await capture(page, 'latency-replay');
  await button(page, '仅当时可见').click();
  await expect(timeline).toHaveCount(0);
  expect(requested.filter(Boolean)).toEqual([decisionId]);
  expect(errors).toEqual([]);
});

test('small screens distinguish simulation, unavailable telemetry and an empty distribution', async ({page}) => {
  const {errors} = await setup(page, {...report, source: 'SIMULATED', windowSize: 0, market: 'UNKNOWN',
    marketAt: null, marketDelayMs: null, clockOffsetMs: null, clockUncertaintyMs: null, phases: {}, queues: [],
    traces: [], counters: {}, slippage: {pairs: 0, expectedBps: null, actualBps: null, gapBps: null}});
  await page.setViewportSize({width: 360, height: 800});
  await page.goto(site + '/#/latency');
  await expect(page.getByText('模拟注入', {exact: true})).toBeVisible();
  await expect(page.getByText('暂无阶段耗时样本')).toBeVisible();
  await expect(page.getByText('暂无交易或信号记录')).toBeVisible();
  await expect(page.getByText('0 ms', {exact: true})).toHaveCount(0);
  await fits(page);
  await capture(page, 'latency-empty-mobile');
  expect(errors).toEqual([]);
});

test('narrow English monitor keeps a live observation, injected data and unknown sources distinct', async ({page}) => {
  const {errors} = await setup(page, {...report, venue: 'LIVE', source: 'LIVE', traces: [
    {...trace, venue: 'LIVE', source: 'LIVE'},
    {...report.traces[1], venue: 'LIVE'},
    {...trace, venue: 'LIVE', source: 'UNKNOWN', signalId: 'signal-19', symbol: 'UNKNOWN-USDT-SWAP'},
    {...trace, symbol: 'WRONG-VENUE', signalId: 'signal-20'},
  ]}, 'LIVE');
  await page.setViewportSize({width: 360, height: 800});
  await page.goto(site + '/#/latency');
  await expect(page.getByText('实盘观测').first()).toBeVisible();
  await button(page, '切换到英文').click();
  await expect(page.getByRole('heading', {name: 'Execution performance'})).toBeVisible();
  await expect(page.getByRole('figure', {name: 'Latency distribution'})).toContainText('77 ms');
  await expect(page.getByText('Live observation', {exact: true})).toHaveCount(2);
  await expect(page.getByText('Simulated input', {exact: true})).toBeVisible();
  await expect(page.getByText('Unknown source', {exact: true})).toBeVisible();
  await expect(page.getByText('WRONG-VENUE')).toHaveCount(0);
  await fits(page);
  await capture(page, 'latency-en-mobile');
  await page.getByText(symbol, {exact: true}).click();
  await expect(page.getByText('Slowest step', {exact: true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

test('an unexpected report venue hides both the dashboard and replay samples', async ({page}) => {
  const {errors} = await setup(page, {...report, venue: 'LIVE', source: 'LIVE'});
  await page.goto(site + '/#/latency');
  const mismatch = page.getByText('耗时数据与当前盘面不符或格式异常，已停止展示。');
  await expect(mismatch).toBeVisible();
  await expect(page.getByText('14 ms', {exact: true})).toHaveCount(0);
  await page.goto(site + '/#/replay?decisionId=' + decisionId);
  await button(page, '毫秒级时间轴').click();
  await expect(mismatch).toBeVisible();
  await expect(page.getByText('signal-17')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('risk and retry milestones, unresolved counts, backlog and the slowest individual batch stay distinct', async ({page}) => {
  const {errors} = await setup(page, {...report, counters: {event_expired: 12, timing_unpersisted: 6,
    journal_retry: 3, shadow_invalid_row: 4, multi_agent_overflow: 2, risk_projection_checked: 15,
    prefilter_ws: 24, single_entry_duplicate_quote: 11, single_position_protect: 49, recovery_event_busy: 5},
    queues: [{name: 'shadow_backlog', active: 0, size: 17, capacity: 0}],
    traces: [{...trace, cause: 'FILL', stages: {risk_algo_wall: 21, risk_algo_1: 12, risk_algo_2: 9,
        risk_wallet: 6, risk_prices: 8, rate_limit_wait: 4},
      timestamps: {...trace.timestamps, riskApprovedAt: '2026-12-18T15:00:00.019Z',
        journalCommittedAt: '2026-12-18T15:00:00.020Z', firstOrderAttemptAt: '2026-12-18T15:00:00.022Z'}}]});
  await page.goto(site + '/#/latency');
  for (const [name, amount] of [['重复订单', '—'], ['调度错失', '—'], ['过期事件', '12'],
    ['日志补写重试', '3'], ['耗时记录未落库', '6'], ['损坏的影子记录', '4'], ['多标的队列过载', '2'],
    ['预筛复用实时盘口', '24'], ['开仓报价重复', '11'], ['持仓保护检查', '49'], ['回报对账繁忙', '5']]) {
    await expect(page.getByText(name, {exact: true}).locator('..').locator('dd')).toHaveText(amount);
  }
  await expect(page.getByText('影子待处理记录', {exact:true}).locator('..').locator('td')).toHaveText(
    ['影子待处理记录', '—', '17', '—', '—']);
  await page.getByText(symbol, {exact:true}).first().click();
  await expect(page.getByText('成交回报', {exact:true})).toBeVisible();
  await expect(page.getByRole('listitem').filter({hasText: /^风控通过/})).toHaveText(/^风控通过\s*2026-12-18 15:00:00\.019$/);
  await expect(page.getByRole('listitem').filter({hasText: /^首次发送尝试/})).toHaveText(/^首次发送尝试\s*2026-12-18 15:00:00\.022$/);
  await expect(page.getByText('最长步骤', {exact:true}).locator('..')).toContainText('条件委托核对 · 第 1 批');
  await expect(page.getByText(/成交耗时仅在发送时的时钟偏移可用/)).toBeVisible();
  await expect(page.getByText('余额与交易限额', {exact:true})).toBeVisible();
  await expect(page.getByText('风险档位与标记价', {exact:true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

test('a parallel market review is shown once and compared with individual steps', async ({page}) => {
  const {errors} = await setup(page, {...report, traces: [{...trace,
    stages: {api: 213, risk_total: 172, risk_wallet: 45, risk_algo_wall: 85, risk_algo_1: 37,
      risk_algo_2: 35, risk_algo_3: 13, risk_quote: 56.125}}]});
  await page.goto(site + '/#/latency');
  await page.getByText(symbol, {exact:true}).first().click();
  await expect(page.getByText('最长步骤', {exact:true}).locator('..')).toContainText('盘口、风险档位与标记价');
  const stage = page.getByRole('term').filter({hasText: /^盘口、风险档位与标记价/});
  await expect(stage).toHaveCount(1);
  await expect(stage.locator('..').locator('dd')).toHaveText('56.125 ms');
  await fits(page);
  expect(errors).toEqual([]);
});

test('closed-bar triggers, cache reuse, mandatory delisting and asynchronous archive are separate measurements', async ({page}) => {
  const {errors} = await setup(page, {...report, counters: {scan_archive_retry: 2, scan_archive_recovered: 1,
    scan_candles_hit: 21, close_scan_completed: 1, delisting_unavailable: 4},
    phases: {...report.phases, scan_archive: report.phases.ack, delisting_refresh: report.phases.ack},
    queues: [{name:'scan_archive', active:1, size:6, capacity:128},
      {name:'close_scan', active:1, size:0, capacity:1}, {name:'delisting', active:1, size:0, capacity:1}]});
  await page.setViewportSize({width: 390, height: 844});
  await page.goto(site + '/#/latency');
  for (const [name, amount] of [['扫描归档重试','2'],['扫描归档补写成功','1'],['已收盘 K 线复用','21'],
    ['收盘扫描完成','1'],['下架公告快照不可用','4']]) {
    await expect(page.getByText(name, {exact:true}).locator('..').locator('dd')).toHaveText(amount);
  }
  await expect(page.getByText('扫描历史归档', {exact:true}).locator('..').locator('td'))
    .toHaveText(['扫描历史归档', '1', '6', '128', '4.7%']);
  await page.getByLabel('统计阶段').selectOption('scan_archive');
  await expect(page.getByRole('figure', {name:'耗时分布'})).toContainText('772 ms');
  await button(page, '切换到英文').click();
  await expect(page.getByText('Scan archive retries', {exact: true})).toBeVisible();
  await expect(page.getByText('Delisting notices', {exact: true})).toBeVisible();
  await expect(page.getByText('Candle close scans', {exact: true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

test('an uncalibrated fill has a separate clock and a timer never shows a made-up exchange timestamp', async ({page}) => {
  const {errors} = await setup(page, {...report, traces: [{...trace, cause: 'TIMER',
    timestamps: {...trace.timestamps, exchangeEventAt: '2026-12-18T14:59:57.001Z'}}]});
  await page.setViewportSize({width: 390, height: 844});
  await page.goto(site + '/#/replay?decisionId=' + decisionId);
  await button(page, '毫秒级时间轴').click();
  const timeline = page.getByRole('region', {name: '毫秒级时间轴'});
  await expect(timeline).toContainText('交易所原始时间，未校准');
  await expect(timeline).toContainText('15:00:00.213');
  await expect(timeline).not.toContainText('14:59:57.001');
  await expect(timeline.locator('ol')).not.toContainText('首笔成交时间');
  await expect(timeline.locator('ol')).toContainText('发送下单请求');
  await fits(page);
  expect(errors).toEqual([]);
});

test('order flow and calibration stay visible without replacing the slowest trading step', async ({page}) => {
  const {errors} = await setup(page, {...report,
    phases: {...report.phases, flow_update: report.phases.ack, shadow_training: report.phases.signal_submit},
    queues: [{name: 'flow_catalog', size: 0, active: 1, capacity: 1}],
    traces: [{...trace, stages: {risk_local: 7, flow_update: 580, shadow_training: 275, shadow_record: 186}}]});
  await page.setViewportSize({width: 390, height: 844});
  await page.goto(site + '/#/latency');
  await expect(page.getByText('订单流订阅清单', {exact: true})).toBeVisible();
  const stage = page.getByLabel('统计阶段');
  const distribution = page.getByRole('figure', {name: '耗时分布'});
  await stage.selectOption({label: '订单流单帧更新'});
  await expect(distribution).toContainText('772 ms');
  await stage.selectOption({label: '概率模型增量更新'});
  await expect(distribution).toContainText('77 ms');
  await page.getByText(symbol, {exact: true}).first().click();
  await expect(page.getByText('最长步骤', {exact: true}).locator('..')).toContainText('本地风控');
  await expect(page.getByText('影子记录写入', {exact: true})).toBeVisible();
  await button(page, '切换到英文').click();
  await expect(page.getByText('Order flow subscriptions', {exact: true})).toBeVisible();
  await expect(page.getByText('Shadow journal write', {exact: true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

test('market screening stays separate from strategy, risk and missed orders in both locales', async ({page}) => {
  const counters = {...report.counters, single_market_screen: 37, strategy_skipped: 9, execution_blocked: 3,
    exchange_rejected: 2, signal_drift: 4, single_paper_quote_overflow: 6, single_paper_quote_unknown: 4, single_screen_projection_stale: 11};
  const screened = {...trace, status: 'SCREENED', reason: 'SKIP_OVEREXTENDED', stages: {strategy: 0.7},
    expectedBps: null, actualBps: null, timestamps: {signalDetectedAt: asOf, signalEvaluatedAt: asOf}};
  const {errors} = await setup(page, {...report, counters, traces: [screened]});
  await page.setViewportSize({width: 390, height: 844});
  await page.goto(site + '/#/latency');
  for (const [name, n] of [['行情预筛未通过', '37'], ['策略未通过', '9'], ['执行中断', '3'],
    ['交易所拒单', '2'], ['报价偏离超限', '4'], ['风控拒绝', '5'], ['延迟错失', '1'], ['模拟保护报价溢出', '6'],
    ['模拟保护报价不可核实', '4'], ['预筛摘要写入冲突', '11']]) {
    const amount = page.getByText(name, {exact: true}).locator('..').locator('dd');
    await expect(amount).toHaveText(n);
    if (name === '行情预筛未通过' || name === '策略未通过') await expect(amount).not.toHaveClass(/text-warning/);
  }
  await page.getByText(symbol, {exact:true}).first().click();
  await expect(page.getByText('行情预筛', {exact:true})).toBeVisible();
  await expect(page.getByText('偏离过大防追高', {exact:true})).toBeVisible();
  await fits(page);
  await button(page, '切换到英文').click();
  await expect(page.getByText('Market screens without a setup', {exact:true})).toBeVisible();
  await expect(page.getByText('Risk rejections', {exact:true})).toBeVisible();
  await expect(page.getByText('Price moved too far to chase', {exact:true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

for (const [reason, zh, en] of [
  ['ENTRY_BOOK_DEPTH_CHANGED', '滑点限制内的最新深度不足', 'Insufficient depth within the slippage limit'],
  ['ENTRY_BOOK_UNCONFIRMED', '无法确认最新盘口深度', 'Latest book depth could not be verified'],
  ['MARKET_UNTRUSTED', '行情连接或数据已失效', 'Market connection or data is no longer valid'],
]) {
  test('explain final quote rejection ' + reason + ' without reporting an expiry', async ({page}) => {
    const rejected = {...trace, status: 'REJECTED', reason, stages: {risk_local: 0.7},
      expectedBps: null, actualBps: null, timestamps: {signalDetectedAt: asOf, signalEvaluatedAt: asOf}};
    const {errors} = await setup(page, {...report, traces: [rejected]});
    await page.setViewportSize({width: 390, height: 844});
    await page.goto(site + '/#/latency');
    await page.getByText(symbol, {exact:true}).first().click();
    await expect(page.getByText(zh, {exact:true})).toBeVisible();
    await fits(page);
    await button(page, '切换到英文').click();
    await expect(page.getByText(en, {exact:true})).toBeVisible();
    await fits(page);
    expect(errors).toEqual([]);
  });
}

test('prefetch counts are distinct from on-demand reads and survive a locale switch', async ({page}) => {
  const {errors} = await setup(page, {...report,
    phases: {...report.phases, direction_warm: report.phases.ack, direction_read: report.phases.signal_submit},
    counters: {direction_prepared: 9, direction_hit: 7, direction_fetch: 3, direction_unverified: 1},
    queues: [{name: 'direction_warm', size: 0, active: 1, capacity: 1}]});
  await page.setViewportSize({width: 390, height: 844});
  await page.goto(site + '/#/latency');
  for (const [name, n] of [['方向 K 线准备完成', '9'], ['首次采用预读 K 线', '7'],
    ['方向 K 线按需请求', '3'], ['预读 K 线未通过核验', '1']]) {
    await expect(page.getByText(name, {exact: true}).locator('..').locator('dd')).toHaveText(n);
  }
  await page.getByLabel('统计阶段').selectOption({label: '方向数据后台准备'});
  await expect(page.getByRole('figure', {name: '耗时分布'})).toContainText('772 ms');
  await button(page, '切换到英文').click();
  await expect(page.getByText('Direction data prefetch', {exact: true})).toBeVisible();
  await expect(page.getByText('Prefetched series activated', {exact: true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

test('a manual intent is timed separately from an observed signal and the entry queue covers market orders', async ({page}) => {
  const {errors} = await setup(page, {...report,
    phases: {trigger_evaluation: report.phases.ack, single_confirmation_wait: report.phases.signal_submit},
    queues: [{name: 'single_confirmation', size: 2, active: 1, capacity: 512}],
    traces: [{...trace, cause: 'MANUAL', stages: {trigger_submit: 22},
      timestamps: {intentCreatedAt:'2026-12-18T14:58:00.000Z', signalEvaluatedAt:'2026-12-18T15:00:00.006Z',
        orderSubmittedAt:'2026-12-18T15:00:00.028Z'}}]});
  await page.goto(site + '/#/latency');
  await expect(page.getByText('开仓复核', {exact: true})).toBeVisible();
  await page.getByLabel('统计阶段').selectOption({label: '触发至开始评估'});
  await page.getByText(symbol, {exact: true}).first().click();
  const timeline = page.locator('ol').filter({hasText:'委托意图创建'});
  await expect(timeline.getByRole('listitem')).toHaveText([
    /^委托意图创建\s*2026-12-18 14:58:00\.000$/,
    /^开始评估信号\s*2026-12-18 15:00:00\.006$/,
    /^发送下单请求\s*2026-12-18 15:00:00\.028$/,
  ]);
  await expect(timeline).not.toContainText('发现信号');
  await expect(timeline).not.toContainText('完成信号评估');
  await button(page, '切换到英文').click();
  await expect(page.getByRole('listitem').filter({hasText: /^Order intent created/})).toHaveText(
    /^Order intent created\s*2026-12-18 14:58:00\.000$/);
  expect(errors).toEqual([]);
});

test('market depth shows fifty-level reuse as part of the WebSocket count and distinguishes REST fallback', async ({page}) => {
  const {errors} = await setup(page, {...report,
    phases:{scan_depth:report.phases.ack, scan_book_filter:report.phases.signal_submit},
    counters:{prefilter_ws:37,prefilter_depth:28,prefilter_rest:3,scan_depth_gap:1,
      scan_depth_invalid:2,scan_depth_timeout:4,scan_depth_unavailable:5}});
  await page.setViewportSize({width:390,height:844});
  await page.goto(site + '/#/latency');
  for (const [name,count] of [['预筛复用实时盘口','37'],['其中复用五十档','28'],['预筛改用 REST','3'],
    ['增量盘口中断','1'],['增量盘口格式异常','2'],['增量盘口断流','4'],['盘口订阅准备失败','5']])
    await expect(page.getByText(name,{exact:true}).locator('..').locator('dd')).toHaveText(count);
  await page.getByLabel('统计阶段').selectOption({label:'预筛盘口单帧更新'});
  await expect(page.getByRole('figure',{name:'耗时分布'})).toContainText('772 ms');
  await button(page,'切换到英文').click();
  await expect(page.getByRole('cell',{name:'Order book screening',exact:true})).toBeVisible();
  await expect(page.getByLabel('Selected stage')).toHaveValue('scan_depth');
  await expect(page.getByText('Including 50-level books',{exact:true})).toBeVisible();
  await fits(page);
  expect(errors).toEqual([]);
});

test('switch between venue and PAPER phase measurements without changing terminal, data or queue', async ({page}) => {
  const simulation = {phases: {strategy: {...report.phases.ack, count: 1, p50: 950, p90: 950, p95: 950,
    p99: 950, max: 950, mean: 950, timeouts: 0, distribution: [0,0,0,0,0,0,0,0,1,0]}},
    counters: {risk_rejected: 67}};
  const {errors, requested} = await setup(page, {...report, simulation});
  await page.setViewportSize({width: 360, height: 800});
  await page.goto(site + '/#/latency');
  const control = page.getByRole('group', {name: '执行样本来源'});
  const main = control.getByRole('button', {name:'盘面执行'});
  const local = control.getByRole('button', {name:'PAPER 演练'});
  await expect(main).toHaveAttribute('aria-pressed','true');
  const histogram = page.getByRole('figure', {name: '耗时分布'});
  await expect(histogram).toContainText('77 ms');
  await expect(histogram).not.toContainText('950 ms');
  const risks = page.getByText('风控拒绝',{exact:true}).locator('..');
  await expect(risks).toContainText('5');
  await local.click();
  await expect(local).toHaveAttribute('aria-pressed','true');
  await expect(histogram).toContainText('950 ms');
  await expect(histogram).not.toContainText('77 ms');
  await expect(risks).toContainText('67');
  await expect(page.getByText('events',{exact:true})).toBeVisible();
  await expect(page.getByText('+0.85 bps',{exact:true})).toBeVisible();
  await expect(page.getByText('ETH-USDT-SWAP',{exact:true})).toBeVisible();
  await fits(page);
  await button(page,'切换到英文').click();
  await expect(button(page,'PAPER drill')).toHaveAttribute('aria-pressed','true');
  await button(page,'Venue execution').click();
  await expect(page.getByRole('figure',{name:'Latency distribution'})).toContainText('77 ms');
  await expect(page.getByText('950 ms',{exact:true})).toHaveCount(0);
  await fits(page);
  expect(requested).toEqual([null]);
  expect(errors).toEqual([]);
});

test('a malformed PAPER timing group cannot become an exchange observation', async ({page}) => {
  const {errors} = await setup(page, {...report, simulation:{phases:{strategy: null},counters:{}}});
  await page.goto(site + '/#/latency');
  await expect(page.getByText('耗时数据与当前盘面不符或格式异常，已停止展示。')).toBeVisible();
  await expect(page.getByText('14 ms', {exact: true})).toHaveCount(0);
  expect(errors).toEqual([]);
});
