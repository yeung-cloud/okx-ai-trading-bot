import type { ReactNode } from 'react';
import { formatNumber, formatPercent } from '../formatters';
import { getLanguage, t } from '../i18n';
import { DetailMetric, directionLabel } from './AgentDetailMetrics';
import type { AgentCandlePayload } from './AgentKlineChart';
import { FixedContractExitAudit, type FixedTradeAudit } from './FixedContractExitAudit';

const protectionLabels: Record<string, string> = {
  PROTECTION_CONFIRMED: '保护单已确认',
  AWAITING_POSITION_UPDATE: '等待持仓张数更新',
  AWAITING_TARGET_AMENDMENT: '等待止盈调整确认',
  SMALL_POSITION_TRAILING: '小仓位追踪止损',
  RUNNER_PROTECTED: '剩余仓位追踪止损',
  AWAITING_STOP_CONFIRMATION: '等待止损确认',
  AWAITING_STOP_AMENDMENT: '等待止损调整确认',
  AWAITING_TARGET_CONFIRMATION: '等待分档止盈确认',
  QUANTITY_RECONCILIATION_PENDING: '持仓张数待核对',
  ENTRY_PARTIALLY_FILLED: '开仓部分成交',
  EXIT_EXECUTION_PENDING: '退出成交待确认',
  RETIRING_LEGACY_OCO: '正在替换旧保护单',
  RETRYING_POST_ONLY: '正在重挂只挂单止盈',
  POST_ONLY_FALLBACK: '只挂单已降级为标记价市价止盈',
  SINGLE_TARGET_PROTECTED: '小仓位单档止盈已就绪',
  AWAITING_ENTRY_FEE: '等待实际开仓费用',
  EXIT_FILL_FACTS_PENDING: '等待退出成交明细',
  RECONCILIATION_PENDING: '等待交易所对账',
  RETIRING_EXIT_ORDERS: '正在清理平仓残单',
  RETIRING_REDUNDANT_STOP: '正在清理重复止损',
  RETIRED: '残单已清理',
};

export type AgentTradeRecord = FixedTradeAudit & {
  id: number;
  agentId: number;
  symbol: string;
  direction: string;
  orderId?: string | null;
  marginUsdt: number;
  leverage: number;
  contractSize: number;
  entryPrice: number;
  tpPrice?: number | null;
  slPrice?: number | null;
  tp2Price?: number | null;
  tp3Price?: number | null;
  confirmedStopPrice?: number | null;
  protectionStatus?: string | null;
  protectionStage?: number | null;
  exitPrice?: number | null;
  realizedPnlUsdt?: number | null;
  feeUsdt?: number | null;
  status: string;
  aiModel?: string | null;
  aiRawDirection?: string | null;
  aiDirectionMode?: string | null;
  signalSource?: string | null;
  analysisReason?: string | null;
  openedAt: string;
  closedAt?: string | null;
};

type Amount = number | null | undefined;
const valid = (value: Amount): value is number => value != null && Number.isFinite(value);
const positive = (value: Amount): value is number => valid(value) && value > 0;
const tone = (value: Amount) => !value ? 'text-ink' : value > 0 ? 'text-up' : 'text-down';

function money(value: Amount, signed = false) {
  if (!valid(value)) return '—';
  return `${signed && value > 0 ? '+' : ''}${formatNumber(value, 4)} USDT`;
}

function price(value: Amount) {
  return positive(value) ? value.toLocaleString(getLanguage(), { maximumSignificantDigits: 12 }) : '—';
}

function changeFrom(entry: Amount, target: Amount) {
  return positive(entry) && positive(target) ? (target - entry) / entry * 100 : null;
}

function tradeFee(trade: AgentTradeRecord) {
  if (trade.status === 'OPEN' && trade.exitPolicyJson && trade.actualEntryFeeUsdt == null) return null;
  return valid(trade.feeUsdt) ? trade.feeUsdt : null;
}

function settledNet(trade: AgentTradeRecord) {
  if (trade.status !== 'CLOSED' || !valid(trade.realizedPnlUsdt)) return null;
  // Paper settlements store the price difference before fees. Exchange settlements already include fees.
  if (trade.orderId?.startsWith('PAPER-')) {
    return valid(trade.feeUsdt) ? trade.realizedPnlUsdt - trade.feeUsdt : null;
  }
  return trade.realizedPnlUsdt;
}

function holdingTime(trade: AgentTradeRecord) {
  const open = trade.status === 'OPEN';
  const end = open ? Date.now() : Date.parse(trade.closedAt ?? '');
  const minutes = Math.floor((end - Date.parse(trade.openedAt)) / 60000);
  if (!Number.isFinite(minutes) || minutes < 0) return null;
  const duration = minutes >= 60
    ? t('{hours}小时 {minutes}分', { hours: Math.floor(minutes / 60), minutes: minutes % 60 })
    : t('{minutes}分', { minutes });
  return t(open ? '已持有 {duration}' : '持有 {duration}', { duration });
}

function PriceProgress({ entry, stop, target, current, confirmedStop }: {
  entry: number; stop: number; target: number; current: number; confirmedStop?: Amount;
}) {
  // Each half spans its own price interval, so the entry stays centered for asymmetric targets and shorts.
  if ((stop - entry) * (target - entry) >= 0) return null;
  function position(value: number) {
    const towardTarget = (value - entry) * (target - entry) >= 0;
    const distance = (value - entry) / (towardTarget ? target - entry : stop - entry);
    return 50 + (towardTarget ? 50 : -50) * Math.min(distance, 1);
  }
  const moved = positive(confirmedStop) && confirmedStop !== stop;
  return <div className="mt-4 rounded-xl border border-line bg-raised p-3">
    <div className="mb-2 flex items-baseline justify-between gap-2">
      <span className="font-medium">{t('当前价格位置')}</span>
      <strong className="tabular-nums">{t('现价')} {price(current)}</strong>
    </div>
    <div aria-hidden="true" className="relative mx-1 h-2 rounded-full bg-linear-to-r from-down/55 via-line to-up/65">
      <span className="absolute inset-y-[-2px] left-1/2 w-px bg-muted" />
      {moved && <span className="absolute inset-y-[-2px] w-0.5 -translate-x-1/2 bg-down" style={{ left: position(confirmedStop) + '%' }} />}
      <span className="absolute top-1/2 size-3.5 -translate-x-1/2 -translate-y-1/2 rounded-full border-2 border-raised bg-ink shadow-sm" style={{ left: position(current) + '%' }} />
    </div>
    <div className="mt-2 grid grid-cols-3 text-[11px] tabular-nums">
      <span className="text-down">{t(moved ? '初始止损' : '计划止损')}<br />{price(stop)}</span>
      <span className="text-center text-muted">{t('开仓价')}<br />{price(entry)}</span>
      <span className="text-right text-up">{t('一档止盈')}<br />{price(target)}</span>
    </div>
    {moved && <p className="mt-2 text-xs text-muted">{t('红色刻度为当前止损价 {price}', { price: price(confirmedStop) })}</p>}
  </div>;
}

function TradeField({ label, children }: { label: string; children: ReactNode }) {
  return <div className="min-w-0 bg-raised p-3">
    <dt className="mb-1 text-xs text-muted">{label}</dt>
    <dd className="wrap-anywhere text-[13px] leading-5 tabular-nums">{children}</dd>
  </div>;
}

const stages = ['初始止损保护中', '已达一档，止损移至保本', '已达二档，已锁定利润', '全部分批止盈完成'];
const levels = ['一档', '二档', '三档'];

function TradeCard({ trade, current, floating }: { trade: AgentTradeRecord; current?: number; floating?: number }) {
  const open = trade.status === 'OPEN';
  const side = trade.direction?.toUpperCase();
  const net = settledNet(trade);
  const amount = open ? floating : net;
  const margin = trade.marginUsdt;
  const entry = trade.entryPrice;
  const stop = positive(trade.initialStopPrice) ? trade.initialStopPrice : trade.slPrice;
  const last = open ? current : trade.exitPrice;
  const change = changeFrom(entry, last);
  const directional = change == null || (side !== 'LONG' && side !== 'SHORT') ? null : side === 'SHORT' ? -change : change;
  const status = open ? '持仓中' : trade.status !== 'CLOSED' ? trade.status
    : net == null ? '已平仓' : net > 0 ? '已平仓（盈利）' : net < 0 ? '已平仓（亏损）' : '已平仓（持平）';
  const duration = holdingTime(trade);
  const notional = positive(trade.initialNotionalUsdt) ? trade.initialNotionalUsdt
    : positive(margin) && positive(trade.leverage) ? margin * trade.leverage : null;
  const sources = [
    trade.signalSource === 'RULE' ? t('行情规则信号') : trade.signalSource === 'AI' ? t('AI 看盘独立判断') : trade.signalSource,
    trade.aiRawDirection ? t('原始判断：{side}', { side: directionLabel(trade.aiRawDirection) }) : null,
    trade.aiDirectionMode === 'REVERSE' ? t('反向 AI') : trade.aiDirectionMode === 'FOLLOW' ? t('跟随 AI') : trade.aiDirectionMode,
  ].filter(Boolean);
  const stage = stages[trade.protectionStage ?? -1];
  const openedAt = Date.parse(trade.openedAt);
  return <article className="rounded-[18px] border border-line bg-canvas p-4 text-xs text-ink">
    <header className="flex flex-wrap items-center gap-2">
      <strong className="text-sm">{trade.symbol}</strong>
      <span className={`rounded-full px-2.5 py-1 font-semibold ${side === 'LONG' ? 'bg-up-soft text-up' : side === 'SHORT' ? 'bg-down-soft text-down' : 'bg-sunken'}`}>{directionLabel(side)}</span>
      <span className={`rounded-md px-2 py-0.5 font-semibold ${open ? 'bg-up-soft text-up' : 'bg-sunken ' + tone(net)}`}>{t(status)}</span>
      {duration && <span className="text-muted">{duration}</span>}
      {trade.aiModel && <span className="wrap-anywhere text-muted">{trade.aiModel === 'REALTIME_SINGLE_SYMBOL' ? t('实时引擎') : trade.aiModel}</span>}
      {Number.isFinite(openedAt) && <time className="text-faint sm:ml-auto" dateTime={trade.openedAt}>{new Date(openedAt).toLocaleString(getLanguage())}</time>}
    </header>
    <dl className="mt-3 grid gap-px overflow-hidden rounded-xl border border-line bg-line min-[420px]:grid-cols-2 sm:grid-cols-3">
      <TradeField label={t('投入保证金与杠杆')}>
        <strong>{money(margin)} · {positive(trade.leverage) ? t('{n}倍', { n: trade.leverage }) : '—'}</strong>
        <p className="text-muted">{t('名义仓位约 {amount}', { amount: money(notional) })}</p>
        {positive(trade.contractSize) && <p className="text-muted">{t('合约数量：{n} 张', { n: formatNumber(trade.contractSize, 8) })}</p>}
      </TradeField>
      <TradeField label={t(open ? '开仓价 → 现价' : '开仓价 → 平仓价')}>
        <strong>{price(entry)} → {price(last)}</strong>
        {open && directional != null ? <p className={tone(directional)}>{t(directional > 0 ? '浮盈' : directional < 0 ? '浮亏' : '持平')} {formatPercent(directional)}</p>
          : change != null && <p className="text-muted">{t('价格变化')} {formatPercent(change)}</p>}
      </TradeField>
      <TradeField label={t(open ? '当前浮动盈亏' : '本笔净盈亏')}>
        <strong className={tone(amount)}>{open && valid(amount) && t(amount > 0 ? '当前浮盈' : amount < 0 ? '当前浮亏' : '持平')} {money(amount, true)}</strong>
        <p className="text-muted">{t('保证金回报率')} {valid(amount) && positive(margin) ? formatPercent(amount / margin * 100) : '—'}</p>
      </TradeField>
      <TradeField label={t('止损防线')}>
        <strong>{price(stop)}</strong> {positive(stop) && positive(entry) && <span className="text-muted">({formatPercent(changeFrom(entry, stop))})</span>}
        {positive(trade.confirmedStopPrice) && trade.confirmedStopPrice !== stop &&
          <p className="font-semibold">{t('当前已移至 {price}', { price: price(trade.confirmedStopPrice) })}</p>}
      </TradeField>
      <TradeField label={t('分批止盈目标')}>
        {[trade.tpPrice, trade.tp2Price, trade.tp3Price].map((target, i) => <p key={levels[i]}>
          <span className="text-muted">{t(levels[i])}</span> <strong>{price(target)}</strong>
          {positive(target) && positive(entry) && <span className="text-muted"> ({formatPercent(changeFrom(entry, target))})</span>}
        </p>)}
      </TradeField>
      <TradeField label={t('持仓保护进度与手续费')}>
        <strong>{stage ? t(stage) : t('保护阶段未记录')}</strong>
        {open && trade.protectionStatus && <p className="text-muted">{t(protectionLabels[trade.protectionStatus] ?? trade.protectionStatus)}</p>}
        <p>{t('手续费')} · {tradeFee(trade) == null ? t('等待交易所回读') : money(tradeFee(trade))}</p>
      </TradeField>
    </dl>
    {open && positive(entry) && positive(stop) && positive(trade.tpPrice) && positive(current) &&
      <PriceProgress entry={entry} stop={stop} target={trade.tpPrice} current={current} confirmedStop={trade.confirmedStopPrice} />}
    <section className="mt-3 rounded-xl bg-up-soft px-3.5 py-3">
      <h3 className="font-semibold">{t(trade.signalSource === 'RULE' ? '这笔交易为何触发' : 'AI 为什么开这单')}</h3>
      <p className="mt-1 whitespace-pre-line wrap-anywhere text-[13px] leading-5">{trade.analysisReason || t('未记录开仓理由')}</p>
      {sources.length > 0 && <p className="mt-1.5 text-muted">{sources.join(' · ')}</p>}
    </section>
    <FixedContractExitAudit trade={trade} />
  </article>;
}

export function AgentTradeDetails({ trades, candles, activeTradeId }: {
  trades: AgentTradeRecord[]; candles?: AgentCandlePayload; activeTradeId?: number;
}) {
  const closed = trades.filter(trade => trade.status === 'CLOSED');
  const open = trades.filter(trade => trade.status === 'OPEN');
  const settled = closed.map(settledNet).filter(valid);
  const wins = settled.filter(value => value > 0).length;
  const losses = settled.filter(value => value < 0).length;
  const flat = settled.length - wins - losses;
  const complete = settled.length === closed.length;
  const net = complete ? settled.reduce((sum, value) => sum + value, 0) : null;
  const fees = trades.map(tradeFee).filter(valid);
  return <div className="space-y-3">
    <dl className="grid grid-cols-2 gap-px overflow-hidden rounded-xl border border-line bg-line sm:grid-cols-4">
      <DetailMetric label={t('总交易')} value={trades.length} note={t('持仓中 {open} 笔 / 已平仓 {closed} 笔', { open: open.length, closed: closed.length })} />
      <DetailMetric label={t('胜率')} value={complete && closed.length ? formatNumber(wins / closed.length * 100, 1) + '%' : '—'}
        note={[t('{wins}赚 {losses}亏', { wins, losses }), flat ? t('{n}持平', { n: flat }) : null,
          !complete ? t('{n}笔待结算', { n: closed.length - settled.length }) : null].filter(Boolean).join(' · ')} />
      <DetailMetric label={t('累计净盈亏')} value={money(net, true)} tone={tone(net)} note={t('已平仓交易合计')} />
      <DetailMetric label={t('累计手续费')} value={money(fees.length ? fees.reduce((sum, fee) => sum + fee, 0) : null)}
        note={fees.length < trades.length ? t('{n}笔费用待确认', { n: trades.length - fees.length }) : undefined} />
    </dl>
    {trades.map(trade => {
      const quote = trade.status === 'OPEN' && candles?.symbol === trade.symbol ? candles : undefined;
      // The candles endpoint reads an exchange position, even for a paper Agent, and defaults missing P&L to zero.
      const pnl = quote?.unrealizedPnl;
      const floating = trade.id === activeTradeId && !trade.orderId?.startsWith('PAPER-') && valid(pnl) && pnl !== 0 ? pnl : undefined;
      return <TradeCard key={trade.id} trade={trade} current={quote?.lastPrice ?? undefined} floating={floating} />;
    })}
  </div>;
}
