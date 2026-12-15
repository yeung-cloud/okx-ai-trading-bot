export const limits = [
  { key: 'trade', title: '单笔最大亏损', base: '下单前净值', ceiling: 1 },
  { key: 'daily', title: '每日最大亏损', base: '日初净值', ceiling: 3 },
  { key: 'drawdown', title: '最大回撤', base: '历史最高净值', ceiling: 15 },
] as const;

type LimitKey = (typeof limits)[number]['key'];
type Limit = { amount: number | null; percent: number | null };
export type FundConfig = {
  version: number;
  capital: number;
  minLeverage: number;
  maxLeverage: number;
} & Record<LimitKey, Limit>;

type LimitDraft = { amount: string; percent: string };
export type FundDraft = {
  capital: string;
  minLeverage: string;
  maxLeverage: string;
} & Record<LimitKey, LimitDraft>;

function decimalText(n: number | null) {
  return n === null ? '' : n.toLocaleString('en-US', { useGrouping: false, maximumFractionDigits: 8 });
}

export function toDraft(config: FundConfig): FundDraft {
  const limit = ({ amount, percent }: Limit) => ({ amount: decimalText(amount), percent: decimalText(percent) });
  return {
    capital: decimalText(config.capital),
    minLeverage: String(config.minLeverage),
    maxLeverage: String(config.maxLeverage),
    trade: limit(config.trade),
    daily: limit(config.daily),
    drawdown: limit(config.drawdown),
  };
}

// Reject exponents, grouping, and values that would change during the JSON number round trip.
function decimal(raw: string) {
  if (!/^[0-9]{1,12}(?:\.[0-9]{1,8})?$/.test(raw)) return NaN;
  const n = Number(raw);
  const normalized = raw.replace(/^0+(?=\d)/, '').replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '');
  return n > 0 && decimalText(n) === normalized ? n : NaN;
}

function limitInput(input: LimitDraft): Limit | null {
  const amount = input.amount === '' ? null : decimal(input.amount);
  const percent = input.percent === '' ? null : decimal(input.percent);
  if (amount === null && percent === null) return null;
  if (amount !== null && !Number.isFinite(amount)) return null;
  if (percent !== null && (!Number.isFinite(percent) || percent > 100)) return null;
  return { amount, percent };
}

export function validate(draft: FundDraft, version: number): FundConfig | string {
  const capital = decimal(draft.capital);
  if (!Number.isFinite(capital)) return '请输入有效的初始本金';
  const minLeverage = Number(draft.minLeverage);
  const maxLeverage = Number(draft.maxLeverage);
  if (![draft.minLeverage, draft.maxLeverage].every(s => /^([1-9]\d?|100)$/.test(s)) || minLeverage > maxLeverage)
    return '杠杆须为 1 至 100 的整数，最低杠杆不能超过最高杠杆';
  const trade = limitInput(draft.trade);
  const daily = limitInput(draft.daily);
  const drawdown = limitInput(draft.drawdown);
  if (!trade || !daily || !drawdown)
    return '每行至少填一项正数，比例不得超过 100%，最多保留 8 位小数';
  return { version, capital, minLeverage, maxLeverage, trade, daily, drawdown };
}

export function previewLimit(draft: FundDraft, rule: (typeof limits)[number]) {
  const limit = limitInput(draft[rule.key]);
  const base = decimal(draft.capital);
  if (!limit || !Number.isFinite(base)) return null;
  const cap = base * rule.ceiling / 100;
  const value = Math.min(rule.key === 'trade' ? 200 : Infinity, limit.amount ?? Infinity,
    base * Math.min(limit.percent ?? Infinity, rule.ceiling) / 100);
  return { value, strict: rule.key === 'trade' && value === cap };
}

type Metrics = { returnPct: number; sharpe: number | null; drawdownPct: number };
type Row = { period: string; strategy: Metrics & { trades: number }; benchmark: Metrics };
export type Report = { status: string; reasons: string[]; metrics: Row[] };

function record(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function metrics(value: unknown) {
  return record(value) && Number.isFinite(value.returnPct) && Number.isFinite(value.drawdownPct)
    && (value.sharpe === null || Number.isFinite(value.sharpe));
}

// This is display data only. A local file never grants trading permissions.
export function isReport(value: unknown): value is Report {
  return record(value) && typeof value.status === 'string' && value.status.length > 0 && value.status.length <= 64
    && Array.isArray(value.reasons) && value.reasons.length <= 256
    && value.reasons.every(r => typeof r === 'string' && r.length <= 4096)
    && Array.isArray(value.metrics) && value.metrics.length <= 256
    && value.metrics.every(row => record(row) && typeof row.period === 'string' && row.period.length <= 128
      && record(row.strategy) && metrics(row.strategy) && metrics(row.benchmark)
      && typeof row.strategy.trades === 'number' && Number.isSafeInteger(row.strategy.trades) && row.strategy.trades >= 0);
}
