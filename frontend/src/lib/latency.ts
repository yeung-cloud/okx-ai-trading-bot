type Metric = number | null;

export type Phase = {
  count: number; p50: Metric; p90: Metric; p95: Metric; p99: Metric;
  max: Metric; mean: Metric; timeouts: number; distribution: number[];
};
export type LatencyTrace = {
  signalId: string; decisionId: string | null; agentId: number | null; symbol: string | null; venue: string;
  cause: string; status: string; reason: string | null; source: string;
  stages: Record<string, Metric>; timestamps: Record<string, string>;
  expectedBps: Metric; actualBps: Metric;
  clockOffsetMs?: Metric; clockUncertaintyMs?: Metric;
};
export type LatencyReport = {
  venue: string; asOf: string; source: string; windowSize: number;
  engine: string; market: string; protection: string; research: string;
  marketAt: string | null; marketDelayMs: Metric; clockOffsetMs: Metric; clockUncertaintyMs: Metric;
  blockedMarkets: number; phases: Record<string, Phase>; counters: Record<string, number>;
  simulation?: {phases: Record<string, Phase>; counters: Record<string, number>} | null;
  queues: {name: string; active: number; size: number; capacity: number}[];
  slippage: {pairs: number; expectedBps: Metric; actualBps: Metric; gapBps: Metric};
  traces: LatencyTrace[];
};

export const phaseNames: Record<string, string> = {
  market_transport: '行情传输', market_processing: '行情处理', trigger_evaluation: '触发至开始评估',
  scheduling: '任务调度', queue_wait: '队列等待', single_entry_wait: '单仓开仓队列等待',
  single_protection_wait: '单仓保护队列等待', features: '特征计算', strategy: '策略判断',
  single_confirmation_wait: '开仓复核队列等待',
  scan_book_filter: '盘口预筛总耗时',
  scan_depth: '预筛盘口单帧更新',
  scan_archive: '扫描归档写入',
  scan_archive_queue: '扫描归档队列等待',
  close_scan_queue: '收盘扫描队列等待',
  delisting_refresh: '下架公告刷新',
  direction_warm: '方向数据后台准备',
  direction_read: '方向 K 线同步读取',
  multi_queue_wait: '多标的队列等待',
  recovery_event_wait: '回报对账队列等待',
  recovery_timer_wait: '定时对账队列等待',
  selection: '候选排序',
  risk_precompute: '风险预计算',
  risk_rules: '合约规则复核',
  risk_intent: '订单意图复核',
  risk_wallet: '余额与交易限额',
  risk_prices: '风险档位与标记价',
  risk_algo_1: '条件委托核对 · 第 1 批',
  risk_algo_2: '条件委托核对 · 第 2 批',
  risk_algo_3: '条件委托核对 · 第 3 批',
  risk_algo_wall: '条件委托核对总耗时',
  risk_quote: '盘口、风险档位与标记价',
  risk_positions: '实时持仓核对',
  risk_equity: '实时权益核对',
  risk_ledger: '账本核对',
  risk_day: '日内风险核对',
  risk_funding: '资金费核对',
  risk_exposure: '敞口核对',
  api_request: '单次接口请求',
  public_api_request: '单次公共接口请求',
  rest_permit: '本地额度等待',
  rest_permit_request: '单次本地额度等待',
  rate_limit_wait: '限流等待',
  clock_wait: '时钟同步等待',
  risk_local: '本地风控', risk_total: '风控总耗时', api: '接口累计等待', database: '数据库访问',
  commit: '事务提交', lock_wait: '锁等待', submit: '提交请求', ack: '受理往返 RTT',
  first_fill: '提交至首次成交回报', final_fill: '提交至完整成交回报', protection: '持仓保护',
  flow_queue_wait: '订单流排队', flow_update: '订单流单帧更新', flow_publish: '订单流窗口推进',
  shadow_training: '概率模型增量更新', shadow_record: '影子记录写入',
  signal_submit: '信号至提交', trigger_submit: '触发至提交', ai_research: 'AI 研究', shadow_compute: '影子计算',
};

const phaseKeys = Object.keys(phaseNames);
export function phaseEntries<T>(values: Record<string, T>): [string, T][] {
  const order = [...phaseKeys, ...Object.keys(values).filter(key => !phaseKeys.includes(key))];
  return order.filter(key => Object.hasOwnProperty.call(values, key)).map(key => [key, values[key]]);
}

// A cumulative latency, separate research task or unknown future field is not an individual execution step.
const summaries = new Set(['trigger_evaluation', 'trigger_submit', 'signal_submit', 'risk_total',
  'risk_algo_wall', 'risk_precompute', 'api', 'scan_archive', 'scan_archive_queue',
  'flow_queue_wait', 'flow_update', 'flow_publish', 'shadow_training', 'shadow_record',
  'direction_warm', 'direction_read',
  'close_scan_queue', 'delisting_refresh', 'first_fill', 'final_fill', 'protection', 'ai_research', 'shadow_compute']);
export function timeline(stages: LatencyTrace['stages']) {
  const steps: [string, number][] = [];
  const other: [string, number][] = [];
  let longest: string | undefined;
  let max = -1;
  for (const [key, value] of phaseEntries(stages)) {
    if (value == null || !Number.isFinite(value) || value < 0) continue;
    if (summaries.has(key) || !phaseKeys.includes(key)) {
      other.push([key, value]);
    } else {
      steps.push([key, value]);
      if (value > max) { longest = key; max = value; }
    }
  }
  return { steps, other, longest };
}

const bounds = ['≤1', '1–5', '5–10', '10–20', '20–50', '50–100', '100–250', '250–500', '500–1000', '>1000'];
export function buckets(counts: number[]) {
  if (!Array.isArray(counts) || counts.length !== bounds.length ||
      !counts.every(n => Number.isSafeInteger(n) && n >= 0) || !counts.some(n => n > 0)) return [];
  return bounds.map((label, i) => ({ label, count: counts[i] }));
}

export function clockTime(instant?: string | null) {
  if (!instant || !Number.isFinite(Date.parse(instant))) return '—';
  return new Date(instant).toISOString().slice(0, 23).replace('T', ' ');
}

export function slipGap(expected: Metric, actual: Metric) {
  return expected != null && actual != null && Number.isFinite(expected) && Number.isFinite(actual)
    ? actual - expected : null;
}

export function selectedTraces(data: LatencyReport, decisionId?: string) {
  return data.traces.filter(row => row.venue === data.venue &&
    (!['DEMO', 'LIVE'].includes(row.source) || row.source === data.venue) &&
    (decisionId === undefined || Boolean(decisionId && row.decisionId === decisionId)));
}

export function latestSubmission(data: LatencyReport): LatencyTrace | undefined {
  if (data.venue !== 'DEMO' && data.venue !== 'LIVE') return;
  let result: LatencyTrace | undefined;
  let latest = -Infinity;
  for (const row of data.traces) {
    if (row.venue !== data.venue || row.source !== data.venue) continue;
    const sent = Date.parse(row.timestamps.orderSubmittedAt);
    if (Number.isFinite(sent) && sent > latest) { latest = sent; result = row; }
  }
  return result;
}

const exchangeStamps = new Set(['exchangeEventAt', 'firstFillAt', 'finalFillAt']);

/** Keep exchange stamps on their own time axis when this order has no usable clock sample. */
export function eventTimes(labels: Record<string, string>, trace: LatencyTrace) {
  const { clockOffsetMs: offset, clockUncertaintyMs: uncertainty, timestamps } = trace;
  const calibrated = typeof offset === 'number' && Number.isFinite(offset)
    && typeof uncertainty === 'number' && Number.isFinite(uncertainty) && uncertainty >= 0;
  const points: [string, string][] = [];
  const uncalibrated: [string, string][] = [];
  for (const point of Object.entries(labels)) {
    const [key] = point;
    if (!Number.isFinite(Date.parse(timestamps[key]))) continue;
    // Older observations may carry a scheduling timestamp under this key.
    if (key === 'exchangeEventAt' && ['TIMER', 'CANDLE'].includes(trace.cause)) continue;
    if (!calibrated && exchangeStamps.has(key)) uncalibrated.push(point);
    else points.push(point);
  }
  const time = (key: string) => Date.parse(timestamps[key]) - (calibrated && exchangeStamps.has(key) ? offset : 0);
  for (const rows of [points, uncalibrated]) rows.sort(([a], [b]) => time(a) - time(b));
  return { points, uncalibrated };
}
