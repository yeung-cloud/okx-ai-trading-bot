export type Observed = { status: string; source: string | null; observedAt: string | null; availableAt: string | null };
export type Metric = Observed & { value: number | null; unit: string };
export type Signal = {
  symbol: string; stage: string; reasons: string[]; rejection: { filterName: string; reason: string; actualValue?: unknown; threshold?: unknown } | null;
  alertId: string; alerts: string[]; metrics: Record<string, Metric>;
  direction: { longScore: number | null; shortScore: number | null; regime: string; programSide: string;
    preferredSide: string; factors: Record<string, number> };
  structure: string | null; action: string | null; rank: number | null; btc: string | null; eth: string | null;
  score: { normalizedScore: number; rankingScore: number; coverageRatio: number;
    dimensionScores: Record<string, number>; missingDimensions: string[] } | null;
};
type Frame = { scanId: string; at: string; status: string; venue: string; version: string; signals: Signal[] };
export type Radar = { frame: Frame | null; history: Pick<Frame, 'scanId' | 'at' | 'status'>[] };
export type Entry = {
  id: number; decisionId: string; scanId: string | null; agentId: number | null; symbol: string | null;
  direction: string | null; stage: string; reason: string | null; price: number | null; at: string;
  version: string; facts: Record<string, unknown> & { signal?: Record<string, unknown> };
};
export type Evidence = Observed & { id: string; field: string; value: string | null };
type Story = Observed & { id: string; title: string; url: string | null; reposts: number; origin: string | null;
  sentiment: string | null; links: (Observed & { url: string | null; originUrl: string | null })[] };
export type Report = {
  generatedAt: string; asOf: string; symbol: string; stage: string; programDirection: string;
  ruleVersion: string; quality: string; mode: string;
  chain: { status: string; chain: string | null; address: string | null; fields: Evidence[];
    mapping: Evidence | null; observations: Evidence[] };
  narrative: { status: string; articleCount: number; independentCount: number; stories: Story[] };
  evidence: Evidence[];
  ai: { status: string; model: string | null; promptVersion: string; direction: string | null;
    dissent: boolean; holdingDissent: boolean; confidence: number | null; support: string[]; counterargument: string;
    missing: string[]; invalidation: string; citations: string[]; reviewOrigins: string[] };
};
type Events = { events: Entry[]; reports: Record<string, Report> };
export type Page = Events & { before: number | null };
export type Sample = {
  decisionId: string; symbol: string; stage: string; side: string; regime: string; aiDirection: string | null; at: string;
  reference: number; return15Pct: number | null; return30Pct: number | null; return60Pct: number | null;
};
export type Execution = {
  decisionId: string; symbol: string; orderId: string; level: string; side: string; fills: number;
  size: number; expected: number | null; vwap: number; adverseBps: number | null;
  feeUsdt: number | null; firstFillLatencyMs: number | null; lastFillLatencyMs: number | null;
};
type Candle = { time: string; open: number; high: number; low: number; close: number; volume: number;
  receivedAt: string | null; knownAtDecision: boolean };
export type Replay = Events & { candles: Candle[]; executions: Execution[]; sample: Sample | null; truncated: boolean; fillsPending?: boolean };
export type Trading = {
  closed: number; wins: number; net: number | null; fees: number | null; funding: number | null; maxDrawdownUsdt: number | null;
};
type Group = { total: number; scored30: number; flat30: number; correct30: number; aiScored30: number; aiCorrect30: number };
export type Summary = {
  asOf: string; truncated: boolean; fillsPending?: boolean; decisions: number; samples: Sample[]; byGroup: Record<string, Group>;
  executions: Execution[]; trading: Trading; paper: Trading;
};

export function evidenceUrl(raw: string | null) {
  if (!raw || raw.length > 2048 || /[\s\\]/.test(raw)) return;
  try {
    const url = new URL(raw);
    if (url.protocol !== 'https:' || url.username || url.password || url.port) return;
    // Evidence links may be external. Never forward query parameters or fragments.
    if (url.search || url.hash) return;
    return url.href;
  } catch { return; }
}

export function asContract(input: string) {
  const asset = input.trim().toUpperCase().replace(/-USDT(?:-SWAP)?$/, '');
  return asset ? asset + '-USDT-SWAP' : '';
}

export function briefValue(value: unknown) {
  if (typeof value === 'string' && value) return value;
  if (typeof value === 'boolean' || Number.isFinite(value)) return String(value);
  return '—';
}

export function metricValue(field?: Metric) {
  return field?.status === 'OK' && Number.isFinite(field.value) ? field.value : null;
}

export function selectDepth(rows: Signal[], symbol?: string) {
  const available = rows.map(r => ({ symbol:r.symbol, bid:metricValue(r.metrics.bidDepth), ask:metricValue(r.metrics.askDepth) }))
    .filter(r => r.bid !== null || r.ask !== null);
  const main = available.slice(0, 12);
  const selected = available.find(r => r.symbol === symbol);
  if (selected && !main.includes(selected)) main[11] = selected;
  return main;
}

export function orderBins(rows: Execution[]) {
  const bins = [0, 0, 0, 0, 0, 0];
  for (const {adverseBps:v} of rows) {
    if (v === null || !Number.isFinite(v)) continue;
    bins[v < 0 ? 0 : v === 0 ? 1 : v <= 1 ? 2 : v <= 3 ? 3 : v <= 5 ? 4 : 5]++;
  }
  return bins;
}

export function chartData(data: Replay, atDecision: boolean) {
  const bars = data.candles.filter(c => !atDecision || c.knownAtDecision)
    .map(c => ({ts:Date.parse(c.time), o:c.open, h:c.high, l:c.low, c:c.close, vol:c.volume}));
  const approved = data.events.find(e => e.stage === 'AUTHORIZED');
  const authorization = approved?.facts;
  const limit = authorization?.orderPrice;
  const order = typeof limit === 'number' && limit > 0 ? limit : approved?.price ?? authorization?.price;
  const signal = authorization?.signal ?? data.events.find(e => e.facts?.signal)?.facts.signal;
  const lines = ([
    [approved ? '委托预期价' : '信号参考价', approved ? order : data.sample?.reference ?? signal?.price, '#9a7347'],
    ['计划止损', authorization?.stop ?? signal?.stop, '#ba5245'],
    ['计划止盈', signal?.target, '#56805d'],
  ] as const).flatMap(([label,price,color]) => typeof price === 'number' && price > 0 && Number.isFinite(price)
    ? [{label,price,color}] : []);
  type Anchor = {at:number; side:'buy'|'sell'|'signal'; price:number};
  const markers: Anchor[] = [];
  const known = new Set(bars.map(v=>v.ts));
  function marker(at:string, price:number | null, side:Anchor['side']) {
    const ts = Date.parse(at);
    if (price && price > 0 && known.has(Math.floor(ts / 60000)*60000)) markers.push({at:ts,price,side});
  }
  if (data.sample) marker(data.sample.at, data.sample.reference, 'signal');
  if (!atDecision) for (const event of data.events) {
    if (event.stage !== 'FILL' || typeof event.facts.executedAt !== 'string') continue;
    const side = String(event.facts.side).toLowerCase();
    if (side === 'buy' || side === 'sell') marker(event.facts.executedAt,event.price,side);
  }
  return {bars,markers,lines:atDecision ? [] : lines};
}
