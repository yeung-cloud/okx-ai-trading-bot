import { ChevronDown } from 'lucide-react';
import { useState } from 'react';
import { Link } from 'react-router-dom';
import { modeKey } from '../../api/terminalSession';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { clockTime, eventTimes, phaseNames, selectedTraces, slipGap, timeline, type LatencyReport, type LatencyTrace } from '../../lib/latency';
import { heading, hint, label, link, num, panel, useResearch } from './shared';

const timestamps: Record<string, string> = {
  exchangeEventAt: '交易所事件', localReceivedAt: '本地接收', signalDetectedAt: '发现信号',
  roundStartedAt: '扫描轮次开始', signalEvaluatedAt: '开始评估信号', decisionCompletedAt: '完成决策',
  intentCreatedAt: '委托意图创建', riskStartedAt: '风控开始',
  riskCompletedAt: '风控完成', journalCommittedAt: '日志已提交', riskApprovedAt: '风控通过',
  firstOrderAttemptAt: '首次发送尝试', orderSubmittedAt: '发送下单请求',
  exchangeAcknowledgedAt: '本地收到受理响应', firstFillAt: '首笔成交时间', finalFillAt: '完整成交时间',
};
const causes: Record<string, string> = {
  BOOK: '盘口更新', TRADE: '成交更新', CANDLE: 'K 线更新', MARK: '标记价格', TICK: '行情更新',
  RESYNC: '重新同步', POSITION: '持仓更新', ORDER: '订单更新', BALANCE: '余额更新', TIMER: '定时任务',
  MANUAL: '手动操作', MAKER: '挂单更新', FILL: '成交回报',
};

export function useLatency(path: string | null) {
  const request = useResearch<LatencyReport>(path);
  const {data} = request;
  const venue = sessionStorage.getItem(modeKey);
  if (data !== undefined && (!data || !['DEMO', 'LIVE', 'DISABLED'].includes(data.venue) ||
    (venue && data.venue !== venue) || (['DEMO', 'LIVE'].includes(data.source) && data.source !== data.venue) ||
    (data.simulation != null && (data.source === 'SIMULATED' || !data.simulation.phases || !data.simulation.counters ||
      !Object.values(data.simulation.phases).every(Boolean))) ||
    !data.phases || !data.counters || !data.slippage || !Array.isArray(data.queues) || !Array.isArray(data.traces) ||
    !data.traces.every(row => row?.stages && row.timestamps) || !Object.values(data.phases).every(Boolean))) {
    return {...request, data: undefined, error: <Alert severity="error">{t('耗时数据与当前盘面不符或格式异常，已停止展示。')}</Alert>};
  }
  return request;
}

export function phaseLabel(name: string) {
  return Object.hasOwnProperty.call(phaseNames, name) ? t(phaseNames[name]) : name;
}
export function milliseconds(value?: number | null) {
  return num(value, 6, ' ms');
}
export function bps(value: number | null, signed = false) {
  return (signed && value != null && value > 0 && Number.isFinite(value) ? '+' : '') + num(value, 5, ' bps');
}
export function SourceBadge({ source }: {source: string}) {
  const title = source === 'DEMO' ? t('模拟盘观测') : source === 'LIVE' ? t('实盘观测')
    : source === 'SIMULATED' ? t('模拟注入') : source === 'DISABLED' ? t('未启用') : t('来源未知');
  return <span className={cn('rounded-md px-2 py-1 text-xs font-medium',
    source === 'DEMO' ? 'bg-accent-soft text-accent-ink' : source === 'LIVE' ? 'bg-down-soft text-down' : 'bg-warning-soft text-warning')}>
    {title}
  </span>;
}

export function MeasurementNote() {
  return <p className={hint}>{t('RTT 从本地发送请求计至收到受理响应，包含网络往返。交易所内部处理耗时未知。')}
    {' '}{t('成交耗时仅在发送时的时钟偏移可用、且校正后时差大于测量误差时展示。时间戳保留交易所成交时间。')}</p>;
}

function TraceDetails({ trace, replay }: {trace: LatencyTrace; replay: boolean}) {
  const {steps, longest, other} = timeline(trace.stages);
  const maximum = longest ? trace.stages[longest] : null;
  const {points, uncalibrated} = eventTimes(timestamps, trace);
  const expiresAt = trace.timestamps.signalExpiresAt;
  const totals: [string, number | null][] = [...other];
  for (const [key, stamp] of [['first_fill', 'firstFillAt'], ['final_fill', 'finalFillAt']]) {
    if (trace.timestamps[stamp] && !other.some(([phase]) => phase === key)) totals.push([key, null]);
  }
  return <div className="space-y-4 pb-5">
    <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[13px]">
      <span className="break-all">{t('信号编号')} · {trace.signalId}</span>
      {trace.decisionId && <span className="break-all">{t('决策编号')} · {trace.decisionId}</span>}
      {trace.reason && <span className="break-all text-warning">{label(trace.reason)}</span>}
      {!replay && trace.decisionId && <Link className={link} to={'/replay?decisionId=' + encodeURIComponent(trace.decisionId)}>
        {t('查看交易复盘')}</Link>}
    </div>
    <div className="grid min-w-0 gap-5 lg:grid-cols-2">
      <div>
        <h3 className="mb-2 text-sm font-semibold">{t('事件时间')} · UTC</h3>
        {points.length ? <ol className="ml-1 border-l border-line-strong">
          {points.map(([key, name]) => <li key={key} className="relative flex flex-wrap items-center justify-between gap-x-2 py-1 pl-4 text-[13px]">
            <i className="absolute -left-[4.5px] top-2.5 size-2 rounded-full bg-accent" aria-hidden />
            {t(name)}<span className="font-mono text-xs text-muted">{clockTime(trace.timestamps[key])}</span>
          </li>)}
        </ol> : !uncalibrated.length && <p className={hint}>{t('暂无事件时间戳')}</p>}
        {uncalibrated.length > 0 && <div className="mt-3 border-t border-line pt-2">
          <h4 className="text-xs font-medium text-warning">{t('交易所原始时间，未校准')} · UTC</h4>
          <dl>{uncalibrated.map(([key, name]) => <div key={key}
            className="flex flex-wrap items-center justify-between gap-x-2 py-1 text-[13px]">
            <dt>{t(name)}</dt><dd className="font-mono text-xs text-muted">{clockTime(trace.timestamps[key])}</dd>
          </div>)}</dl>
        </div>}
        {expiresAt && <p className={cn(hint, 'mt-2')}>{t('信号有效期截止')} · {clockTime(expiresAt)}</p>}
        {trace.timestamps.orderSubmittedAt && <p className={cn(hint, 'mt-2')}>
          {t('本次发送时钟偏移')} {milliseconds(trace.clockOffsetMs)}
          {' · '}{t('本次测量误差')} {milliseconds(trace.clockUncertaintyMs)}
        </p>}
      </div>
      <div>
        <h3 className="mb-2 text-sm font-semibold">{t('执行步骤')}</h3>
        {steps.length ? <dl className="space-y-2">
          {steps.map(([key, value]) => <div key={key}>
            <div className={cn('flex flex-wrap items-baseline justify-between gap-x-2 text-[13px]',
              key === longest && 'font-semibold text-accent-ink')}>
              <dt>{phaseLabel(key)}{key === longest && <span className="ml-2 text-xs">{t('最长步骤')}</span>}</dt>
              <dd className="tabular-nums">{milliseconds(value)}</dd>
            </div>
            <div className="mt-1 h-1 overflow-hidden rounded-full bg-sunken" aria-hidden>
              <div className={cn('h-full rounded-full', key === longest ? 'bg-accent' : 'bg-accent/45')}
                style={{ width: (maximum ? value * 100 / maximum : 0) + '%' }} />
            </div>
          </div>)}
        </dl> : <p className={hint}>{t('暂无分步耗时')}</p>}
        {totals.length > 0 && <><h3 className="mb-1 mt-4 text-sm font-semibold">{t('累计耗时与其他观测')}</h3>
          <dl>{totals.map(([key, value]) => <div key={key} className="flex flex-wrap justify-between gap-x-2 py-0.5 text-[13px]">
            <dt className="break-all text-muted">{phaseLabel(key)}</dt><dd className="tabular-nums">{milliseconds(value)}</dd>
          </div>)}</dl></>}
      </div>
    </div>
    <dl className="grid gap-2 rounded-xl bg-sunken px-4 py-3 text-sm sm:grid-cols-3">
      {[[t('预计滑点'), bps(trace.expectedBps)], [t('实际滑点'), bps(trace.actualBps)],
        [t('实际减预计'), bps(slipGap(trace.expectedBps, trace.actualBps), true)]].map(([name, value]) =>
        <div className="flex flex-wrap justify-between gap-x-3 sm:block" key={name}>
          <dt className={hint}>{name}</dt><dd className="font-medium tabular-nums">{value}</dd>
        </div>)}
    </dl>
  </div>;
}

function TraceRow({trace, replay}: {trace: LatencyTrace; replay: boolean}) {
  const [expanded, setExpanded] = useState(replay);
  const at = trace.timestamps.signalDetectedAt ?? trace.timestamps.localReceivedAt ?? trace.timestamps.exchangeEventAt;
  return <div className="min-w-0 border-t border-line">
    <button type="button" aria-expanded={expanded} onClick={() => setExpanded(!expanded)}
      className="flex w-full min-w-0 items-center justify-between gap-2 py-4 text-left text-[13px]">
      <span className="grid min-w-0 flex-1 gap-2 lg:grid-cols-[minmax(0,1.3fr)_minmax(0,1fr)_minmax(0,1fr)] lg:items-center">
        <span className="min-w-0">
          <span className="flex flex-wrap items-center gap-2"><strong className="break-all text-[14px]">{trace.symbol || '—'}</strong>
            <SourceBadge source={trace.source}/></span>
          <span className="mt-1 block font-mono text-xs text-muted">{clockTime(at)} UTC</span>
        </span>
        <span className="min-w-0 break-words">{trace.agentId != null && <>Agent {trace.agentId} · </>}
          <span>{Object.hasOwnProperty.call(causes, trace.cause) ? t(causes[trace.cause]) : label(trace.cause)}</span>
          <span className="ml-2 font-medium">{trace.status === 'OBSERVED' ? t('已观测')
            : trace.status === 'ACK' ? t('交易所回执') : trace.status === 'UNKNOWN' ? t('回报不确定')
            : trace.status === 'SUBMITTED' ? t('已提交') : trace.status === 'SIMULATED' ? t('本地模拟') : label(trace.status)}</span>
        </span>
        <span className="flex flex-wrap gap-x-4 tabular-nums">
          <span><span className="text-muted">{t('信号至提交')} </span>{milliseconds(trace.stages.signal_submit)}</span>
          <span><span className="text-muted">RTT </span>{milliseconds(trace.stages.ack)}</span>
        </span>
      </span>
      <ChevronDown size={16} className={cn('shrink-0 text-muted', expanded && 'rotate-180')} />
    </button>
    {expanded && <TraceDetails trace={trace} replay={replay}/>}
  </div>;
}

export function TraceList({data, decisionId, fillsPending}: {data: LatencyReport; decisionId?: string; fillsPending?: boolean}) {
  const [limit, setLimit] = useState(10);
  const traces = selectedTraces(data, decisionId);
  if (!traces.length) return <p className={cn(hint, 'py-4')}>
    {decisionId ? t('这笔决策暂无耗时记录') : t('暂无交易或信号记录')}</p>;
  return <>
    <div className="my-3 space-y-1">
      {decisionId && <MeasurementNote/>}
      <p className={hint}>{t('阶段耗时可能重叠。最长步骤仅比较单项执行耗时，累计耗时和并行研究单列。')}</p>
    </div>
    {traces.slice(0, limit).map(trace => <TraceRow key={trace.signalId}
      trace={fillsPending ? {...trace, actualBps: null} : trace} replay={!!decisionId} />)}
    {traces.length > limit && <Button onClick={() => setLimit(limit + 10)}>{t('显示更多')}</Button>}
  </>;
}

export function ReplayLatency({decisionId, fillsPending}: {decisionId: string; fillsPending?: boolean}) {
  const [open, setOpen] = useState(false);
  const {data, error, refresh, loading} = useLatency(open ? 'latency?decisionId=' + encodeURIComponent(decisionId) : null);
  return <section className={panel} aria-label={t('毫秒级时间轴')}>
    <div className="flex flex-wrap items-center justify-between gap-2">
      <h2 className={heading}>
        <button type="button" className="flex items-center gap-2" aria-expanded={open} onClick={() => setOpen(!open)}>
          {t('毫秒级时间轴')}<ChevronDown size={16} className={open ? 'rotate-180' : undefined} />
        </button>
      </h2>
      {open && <Button variant="quiet" disabled={loading} onClick={refresh}>{t('刷新时间轴')}</Button>}
    </div>
    {open && <>{error}{data ? <TraceList data={data} decisionId={decisionId} fillsPending={fillsPending}/> : loading && <PanelState loading/>}</>}
  </section>;
}
