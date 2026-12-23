import { useEffect, useState } from 'react';
import { PageHeader, PageShell } from '../../components/PageShell';
import { PanelState } from '../../components/PanelState';
import { Button } from '../../components/ui/button';
import { SelectInput } from '../../components/ui/field';
import { TableCell, TableRow } from '../../components/ui/table';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { buckets, clockTime, latestSubmission, phaseEntries, type LatencyReport, type Phase } from '../../lib/latency';
import { bps, MeasurementNote, milliseconds, phaseLabel, SourceBadge, TraceList, useLatency } from './LatencyTimeline';
import { control, heading, hint, label, num, panel, ScrollTable, Stats } from './shared';

const health: Record<string, string> = {
  WARMING_UP: '预热中', READY: '就绪', PAUSED: '已暂停', HEALTHY: '正常', STALE: '已过期', UNKNOWN: '未知',
  DISABLED: '未启用', DEGRADED: '降级', ACTIVE: '运行中', BLOCKED: '已拦截', CONNECTED: '已连接',
  DISCONNECTED: '未连接', RECOVERING: '恢复中', UNBOUND: '未绑定', EMERGENCY_STOP: '紧急停止',
};
function Health({status}: {status: string}) {
  const ready = ['READY', 'ACTIVE', 'CONNECTED', 'HEALTHY'].includes(status);
  const bad = ['BLOCKED', 'DISCONNECTED', 'EMERGENCY_STOP', 'FAILED', 'ERROR'].includes(status);
  return <span className={cn('inline-flex max-w-full items-center gap-2 break-all',
    ready ? 'text-up' : bad ? 'text-down' : 'text-warning')}>
    <i aria-hidden className="size-2 shrink-0 rounded-full bg-current"/>
    {Object.hasOwnProperty.call(health, status) ? t(health[status]) : label(status)}
  </span>;
}

function HealthSummary({data}: {data: LatencyReport}) {
  const latest = latestSubmission(data);
  const metrics = [
    [t('行情延迟'), milliseconds(data.marketDelayMs)], [t('受限合约'), num(data.blockedMarkets, 0)],
    [t('时钟偏移'), milliseconds(data.clockOffsetMs)], [t('时钟不确定度'), milliseconds(data.clockUncertaintyMs)],
    [t('最近行情') + ' · UTC', clockTime(data.marketAt)],
    [t('最近提交') + ' · UTC', clockTime(latest?.timestamps.orderSubmittedAt)],
    [t('最近一次信号至提交'), milliseconds(latest?.stages.signal_submit)],
    [t('最近一次受理往返'), milliseconds(latest?.stages.ack)],
  ];
  return <section className="space-y-3" aria-label={t('通道健康')}>
    <Stats rows={[
      ['执行引擎', <Health status={data.engine}/>], ['行情 WS', <Health status={data.market}/>],
      ['持仓保护', <Health status={data.protection}/>], ['影子研究通道', <Health status={data.research}/>],
    ]}/>
    <dl className="flex flex-wrap gap-x-6 gap-y-2 px-1 text-[13px] leading-5">
      {metrics.map(([name, value]) => <div key={name} className="flex flex-wrap gap-x-2">
        <dt className="text-muted">{name}</dt><dd className="font-medium tabular-nums">{value}</dd>
      </div>)}
    </dl>
  </section>;
}

const quantiles = [['p50', 'P50'], ['p90', 'P90'], ['p95', 'P95'], ['p99', 'P99'], ['max', 'MAX'], ['mean', '均值']] as const;
function Histogram({phase}: {phase: Phase}) {
  const rows = buckets(phase.distribution);
  const maxCount = Math.max(1, ...rows.map(row => row.count));
  return <figure aria-label={t('耗时分布')} className="my-4 grid min-w-0 gap-5 lg:grid-cols-[minmax(0,2fr)_minmax(0,3fr)]">
    <div className="min-w-0 rounded-2xl bg-sunken p-4 sm:p-5">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h3 className="font-medium">{t('耗时分位数')}</h3>
        <span className={hint}>{t('样本')} {num(phase.count, 0)} · {t('累计超时')} {num(phase.timeouts, 0)}</span>
      </div>
      <dl className="mt-4 grid grid-cols-2 gap-x-2 gap-y-4">
        {quantiles.map(([field, name]) => <div key={field} className={cn('min-w-0', field === 'p95' && 'text-accent-ink')}>
          <dt className={hint}>{t(name)}</dt>
          <dd className="break-words text-lg font-semibold tracking-tight tabular-nums sm:text-[21px]">
            {phase.count > 0 ? milliseconds(phase[field]) : '—'}</dd>
        </div>)}
      </dl>
    </div>
    <div className="flex min-w-0 flex-col justify-center">
      <p className={cn(hint, 'mb-2 flex justify-between gap-2')}><span>{t('耗时区间 (ms)')}</span><span>{t('样本数')}</span></p>
      {rows.length && phase.count > 0 ? <dl className="space-y-1">
        {rows.map(({label: range, count}) => <div key={range} className="flex items-center gap-3 text-xs tabular-nums">
          <dt className="w-16 shrink-0 text-right text-muted">{range}</dt>
          <dd className="flex min-w-0 flex-1 items-center gap-2">
            <div aria-hidden className="h-3 flex-1 overflow-hidden rounded-r-sm bg-sunken">
              <div className={cn('h-full rounded-r-sm', count === maxCount ? 'bg-accent' : 'bg-accent/55')}
                style={{width: (count * 100 / maxCount) + '%'}}/>
            </div>
            <span className="min-w-10 text-right">{num(count, 0)}</span>
          </dd>
        </div>)}
      </dl> : <p className={hint}>{t('暂无分布数据')}</p>}
      <p className={cn(hint, 'mt-2')}>{t('每个区间包含右端点，最后一档统计超过 1000 ms 的样本。')}</p>
    </div>
  </figure>;
}

function StageReport({phases}: {phases: LatencyReport['phases']}) {
  const [selected, setSelected] = useState('signal_submit');
  const rows = phaseEntries(phases);
  const active = rows.find(([key, value]) => key === selected && value.count > 0)
    ?? rows.find(([, value]) => value.count > 0);
  return <section className={panel}>
    <div className="flex flex-wrap items-center justify-between gap-2">
      <h2 className={heading}>{t('阶段耗时')}</h2>
      {active && <SelectInput aria-label={t('统计阶段')} className={control} value={active[0]}
        onChange={e => setSelected(e.target.value)}>
        {rows.map(([key, stage]) => <option value={key} key={key} disabled={!stage.count}>{phaseLabel(key)}</option>)}
      </SelectInput>}
    </div>
    {active ? <Histogram phase={active[1]}/> : <p className={cn(hint, 'my-4')}>{t('暂无阶段耗时样本')}</p>}
    <MeasurementNote/>
    {rows.length > 0 && <div className="mt-3">
      <ScrollTable limit headers={['阶段 (ms)', '样本', ...quantiles.map(([, name]) => name), '累计超时']}>
        {rows.map(([key, phase]) => <TableRow key={key} className={active?.[0] === key ? 'bg-accent-soft' : undefined}>
          <TableCell className="pl-2">{phaseLabel(key)}</TableCell>
          <TableCell>{num(phase.count, 0)}</TableCell>
          {quantiles.map(([field]) => <TableCell key={field}>{phase.count > 0 ? num(phase[field], 6) : '—'}</TableCell>)}
          <TableCell className={phase.timeouts > 0 ? 'text-warning' : undefined}>{num(phase.timeouts, 0)}</TableCell>
        </TableRow>)}
      </ScrollTable>
    </div>}
  </section>;
}

const baseCounts: Record<string, string> = {
  expired: '信号过期', missed: '延迟错失', risk_rejected: '风控拒绝', duplicate_signals: '重复信号',
  duplicate_orders: '重复订单', unknown_order: '未知订单', stale: '过期行情', timeout: '超时',
  overload: '队列过载', missed_schedule: '调度错失',
};
const counts: Record<string, string> = {
  ...baseCounts,
  scan_archive_retry: '扫描归档重试',
  scan_archive_recovered: '扫描归档补写成功',
  scan_archive_duplicate: '重复归档已去重',
  scan_archive_overflow: '扫描归档队列过载',
  scan_archive_failed: '扫描归档失败',
  scan_archive_incomplete_shutdown: '停机时归档未完成',
  scan_candles_hit: '已收盘 K 线复用',
  scan_candles_fetch: '扫描 K 线请求',
  direction_hit: '首次采用预读 K 线',
  direction_fetch: '方向 K 线按需请求',
  direction_prepared: '方向 K 线准备完成',
  direction_unverified: '预读 K 线未通过核验',
  direction_unavailable: '预读 K 线失败',
  direction_busy: '后台准备仍在运行',
  direction_prepare_failed: '方向数据准备失败',
  scan_candles_unverified: 'K 线未满足复用条件',
  delisting_refreshed: '下架公告已更新',
  delisting_failed: '下架公告刷新失败',
  delisting_rejected: '下架公告刷新队列拒绝',
  delisting_unavailable: '下架公告快照不可用',
  close_scan_unavailable: '收盘触发已失效',
  close_scan_duplicate: '收盘重复推送',
  close_scan_completed: '收盘扫描完成',
  close_scan_failed: '收盘扫描失败',
  close_scan_skipped: '收盘扫描未进入决策',
  close_scan_overflow: '收盘扫描队列过载',
  prefilter_ws: '预筛复用实时盘口',
  prefilter_depth: '其中复用五十档',
  prefilter_rest: '预筛改用 REST',
  scan_depth_gap: '增量盘口中断',
  scan_depth_invalid: '增量盘口格式异常',
  scan_depth_timeout: '增量盘口断流',
  scan_depth_unavailable: '盘口订阅准备失败',
  single_pending_reconcile: '待开仓委托对账',
  single_position_protect: '持仓保护检查',
  single_unsubscribe_failed: '单仓取消订阅失败',
  single_entry_duplicate_quote: '开仓报价重复',
  single_protection_duplicate_quote: '保护报价重复',
  single_entry_duplicate_wakeup: '开仓唤醒重复',
  single_protection_duplicate_wakeup: '保护唤醒重复',
  single_entry_coalesced: '开仓唤醒合并',
  single_protection_coalesced: '保护唤醒合并',
  single_entry_overflow: '开仓队列过载',
  single_protection_overflow: '保护队列过载',
  single_entry_failed: '开仓任务失败',
  single_protection_failed: '保护任务失败',
  recovery_event_overflow: '回报对账过载',
  recovery_event_coalesced: '回报对账合并',
  recovery_event_failed: '回报对账失败',
  recovery_event_busy: '回报对账繁忙',
  recovery_timer_overflow: '定时对账过载',
  recovery_timer_coalesced: '定时对账合并',
  recovery_timer_failed: '定时对账失败',
  recovery_timer_busy: '定时对账繁忙',
  recovery_unsubscribe_failed: '对账取消订阅失败',
  rest_permit_overflow: '本地限流队列过载',
  rest_permit_timeout: '本地限流等待超时',
  private_orders_rejected: '订单回报队列拒绝',
  private_rest_rejected: '私有状态核对队列拒绝',
  market_subscription_timeout: '行情订阅超时',
  api_timeout: '外部请求超时',
  ai_research_timeout: 'AI 研究超时',
  event_expired: '过期事件',
  duplicate_events: '重复事件',
  journal_retry: '日志补写重试',
  journal_unpersisted: '日志补写队列已满',
  timing_retry: '耗时记录重试',
  timing_unpersisted: '耗时记录未落库',
  timing_storage_unavailable: '耗时记录读取失败',
  telemetry_failure: '监控采集失败',
  multi_agent_overflow: '多标的队列过载',
  multi_agent_rejected: '多标的任务被拒',
  risk_projection_checked: '风险快照核对次数',
  risk_order_observation_difference: '挂单快照差异',
  risk_position_observation_difference: '持仓快照差异',
  flow_overflow: '订单流队列过载',
  shadow_invalid_row: '损坏的影子记录',
  shadow_invalid: '无效影子输入',
  shadow_retry: '影子任务重试',
  shadow_deferred: '影子任务延期',
  shadow_label_out_of_order: '影子标签乱序',
  shadow_concurrent_writer: '影子记录写入冲突',
  market_gap_backfilled: '行情缺口修复',
  market_sequence_gap: '行情序列缺口',
  invalid_market_time: '行情时间异常',
  market_repair_failed: '行情修复失败',
  market_repair_rejected: '行情修复队列拒绝',
  market_persist_rejected: '行情持久化队列拒绝',
  single_market_screen: '行情预筛未通过',
  strategy_skipped: '策略未通过',
  execution_blocked: '执行中断',
  exchange_rejected: '交易所拒单',
  signal_drift: '报价偏离超限',
  single_screen_projection_stale: '预筛摘要写入冲突',
  single_paper_quote_unknown: '模拟保护报价不可核实',
  single_paper_quote_overflow: '模拟保护报价溢出',
  single_entry_obsolete: '旧开仓任务失效',
  single_event_expired: '单仓事件过期',
  single_entry_became_protection: '开仓转持仓保护',
  single_maker_early_report: '挂单提前回报',
  single_maker_throttled: '挂单轮询节流',
  single_maker_unreadable: '挂单记录不可读',
  single_binding_unavailable: '账户绑定不可用',
  single_timer_overflow: '定时队列过载',
  single_confirmation_overflow: '开仓复核过载',
  ai_research_overflow: 'AI 研究队列过载',
  clock_unavailable: '时钟同步失败',
  event_listener_failure: '事件处理失败',
  exchange_limited: '交易所限流',
  fill_window_incomplete: '成交窗口不完整',
  fill_window_unavailable: '成交窗口不可用',
  terminal_unavailable: '终端状态不可用',
  recovery_discovery_failed: '待对账账户读取失败',
};
const queueNames: Record<string, string> = {
  research_model: 'AI 研究',
  research_reports: '证据与复盘',
  research_chain: '链上核验',
  holding_reviews: '持仓复判',
  delisting: '下架公告',
  close_scan: '收盘扫描',
  scan_archive: '扫描历史归档',
  market_io: '行情异步写入',
  rest_trade: '订单接口限流',
  rest_algo_list: '策略挂单查询限流',
  rest_account: '其他账户接口限流',
  rest_account_balance: '余额接口限流',
  rest_account_positions: '持仓接口限流',
  rest_account_config: '账户配置接口限流',
  rest_account_max_size: '最大下单量接口限流',
  rest_account_set_leverage: '杠杆接口限流',
  rest_market_candles: 'K 线接口限流',
  rest_market_books: '盘口接口限流',
  rest_market_other: '其他行情接口限流',
  rest_public_data: '公共数据接口限流',
  rest_rubik_stat: '统计接口限流',
  private_orders: '私有订单回报',
  private_rest: '私有状态核对',
  direction_warm: '方向数据预读',
  flow_feed: '订单流数据', flow_catalog: '订单流订阅清单',
  shadow_backlog: '影子待处理记录',
  shadow: '影子分析',
  single_entry: '单仓开仓',
  single_protection: '单仓保护',
  single_confirmation: '开仓复核',
  single_timer: '定时唤醒',
  recovery_event: '回报对账',
  recovery_timer: '定时对账',
  multi_agent: '多标的扫描',
  journal: '日志写入',
  journal_retry: '日志补写',
  timing: '耗时记录',
  market_repair: '行情修复',
};
const activityCounts = new Set([
  'single_market_screen', 'strategy_skipped',
  'direction_hit', 'direction_fetch', 'direction_prepared', 'direction_busy',
  'scan_archive_recovered', 'scan_archive_duplicate', 'scan_candles_hit', 'scan_candles_fetch',
  'close_scan_completed', 'close_scan_duplicate', 'delisting_refreshed',
  'risk_projection_checked', 'market_gap_backfilled', 'single_entry_became_protection',
  'prefilter_ws', 'prefilter_depth', 'prefilter_rest', 'single_position_protect', 'single_pending_reconcile', 'single_maker_early_report',
  'single_maker_throttled', 'single_protection_coalesced', 'single_entry_coalesced',
  'recovery_event_coalesced', 'recovery_timer_coalesced',
]);
function Diagnostics({data, counters}: {data: LatencyReport; counters: LatencyReport['counters']}) {
  const {slippage, queues} = data;
  const keys = [...new Set([...Object.keys(baseCounts), ...Object.keys(counters)])];
  return <>
    <div className="grid min-w-0 gap-4 xl:grid-cols-2">
      <section className={panel}>
        <h2 className={heading}>{t('信号与订单异常')}</h2>
        <p className={cn(hint,'mt-2')}>{t('行情预筛和策略未通过单独计数。相同方向的多次观察可能属于同一个机会。')}</p>
        <p className={cn(hint,'mt-2')}>{t('延迟错失仅统计风控已通过、授权已落库，最终因信号过期未发出的记录。缺少调度或订单证据时显示横线。')}</p>
        <dl className="mt-3 grid gap-x-6 sm:grid-cols-2">
          {keys.map(key => <div key={key} className="flex min-w-0 items-baseline justify-between gap-2 border-t border-line py-2 text-[13px]">
            <dt className="break-all text-muted">{Object.hasOwnProperty.call(counts, key) ? t(counts[key]) : key}</dt>
            <dd className={cn('font-medium tabular-nums', counters[key] > 0 && !activityCounts.has(key) && 'text-warning')}>{num(counters[key], 0)}</dd>
          </div>)}
        </dl>
      </section>
      <section className={panel}>
        <h2 className={cn(heading, 'mb-2')}>{t('任务队列')}</h2>
        <p className={cn(hint,'mb-3')}>{t('队列显示当前盘面全部工作线程的负载。私有订单回报按分组汇总，单个分组可能先满。')}</p>
        {queues.length ? <ScrollTable headers={['队列', '执行中', '排队中', '容量', '占用率']}>
          {queues.map(q => <TableRow key={q.name}>
            <TableCell>{Object.hasOwnProperty.call(queueNames, q.name) ? t(queueNames[q.name]) : q.name}</TableCell>
            <TableCell>{q.name === 'shadow_backlog' || q.name.startsWith('rest_') ? '—' : num(q.active, 0)}</TableCell>
            <TableCell>{num(q.size, 0)}</TableCell><TableCell>{q.capacity > 0 ? num(q.capacity, 0) : '—'}</TableCell>
            <TableCell className={q.capacity > 0 && q.size >= q.capacity ? 'text-warning' : undefined}>
              {q.capacity > 0 && Number.isFinite(q.size) ? num(q.size * 100 / q.capacity, 1, '%') : '—'}
            </TableCell>
          </TableRow>)}
        </ScrollTable> : <p className={hint}>{t('暂无队列快照')}</p>}
        {queues.some(q => q.name === 'shadow_backlog') &&
          <p className={cn(hint,'mt-2')}>{t('队列占用率只统计排队中的任务。影子待处理记录来自数据库，没有固定队列容量。')}</p>}
      </section>
    </div>
    <section className="space-y-2" aria-label={t('滑点对比')}>
      <Stats rows={[
        ['滑点配对样本', num(slippage.pairs, 0)], ['预计滑点', slippage.pairs ? bps(slippage.expectedBps) : '—'],
        ['实际滑点', slippage.pairs ? bps(slippage.actualBps) : '—'],
        ['实际减预计', slippage.pairs ? bps(slippage.gapBps, true) : '—'],
      ]}/>
    </section>
  </>;
}

function ExecutionSources({data}: {data: LatencyReport}) {
  const [paper, setPaper] = useState(false);
  const measurements = paper && data.simulation ? data.simulation : data;
  const drill = measurements !== data;
  return <>
    {data.simulation && <div className="flex flex-wrap items-center gap-x-4 gap-y-2">
      <div className="inline-flex flex-wrap rounded-2xl bg-sunken p-1" role="group" aria-label={t('执行样本来源')}>
        <Button aria-pressed={!drill} variant={drill ? 'quiet' : 'primary'} onClick={() => setPaper(false)}>{t('盘面执行')}</Button>
        <Button aria-pressed={drill} variant={drill ? 'primary' : 'quiet'} onClick={() => setPaper(true)}>{t('PAPER 演练')}</Button>
      </div>
      <p className={cn(hint, 'min-w-0 flex-1 basis-72')}>{t('只切换执行耗时与异常计数。队列和健康状态属于当前盘面，滑点仅取已核实的交易所成交。')}</p>
    </div>}
    <StageReport key={drill ? 'paper' : data.source} phases={measurements.phases}/>
    <Diagnostics data={data} counters={measurements.counters}/>
  </>;
}

export default function LatencyPage() {
  const [auto, setAuto] = useState(true);
  const {data, loading, error, refresh} = useLatency('latency');
  // Changing useResearch's poll interval reloads immediately, even when pausing.
  useEffect(() => {
    if (!auto || loading) return;
    const timer = window.setTimeout(refresh, 15000);
    return () => window.clearTimeout(timer);
  }, [auto, loading, refresh]);
  return <PageShell title={t('交易性能监控')} maxWidth={1380}>
    <div className="flex min-w-0 flex-col gap-4">
      <PageHeader title={t('交易性能监控')} status={data && <SourceBadge source={data.source}/>}
        subtitle={data && <>{label(data.venue)} · {clockTime(data.asOf)} UTC · {t('每阶段样本上限')} {num(data.windowSize, 0)}
          {' · '}{auto ? t('每 15 秒刷新') : t('已暂停刷新')}</>}
        onRefresh={refresh} refreshing={loading}
        actions={<Button variant="quiet" onClick={() => setAuto(!auto)}>{auto ? t('暂停刷新') : t('恢复刷新')}</Button>}/>
      {error}
      {data ? <>
        <HealthSummary data={data}/>
        <ExecutionSources key={data.venue} data={data}/>
        <section className={panel}>
          <h2 className={heading}>{t('最近交易与信号')}</h2>
          <TraceList data={data}/>
        </section>
      </> : loading && <PanelState className={panel} loading/>}
    </div>
  </PageShell>;
}
