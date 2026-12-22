import { useEffect, useMemo, useRef, useState } from 'react';
import { useNotify } from 'react-admin';
import { useNavigate } from 'react-router-dom';
import { RefreshCw } from 'lucide-react';
import { MarketChart } from '../components/MarketChart';
import { quantApi } from '../api/quantApi';
import { ClosePositionButton, ClosePositionDialog, tradingModeLabel, useClosePosition } from '../components/ClosePositionDialog';
import { PageHeader, PageShell } from '../components/PageShell';
import { PanelState } from '../components/PanelState';
import { TradingStatusStrip } from '../components/TradingStatusStrip';
import { Alert } from '../components/ui/alert';
import { Button } from '../components/ui/button';
import { ConfirmDialog } from '../components/ui/confirm-dialog';
import { Dialog, DialogContent } from '../components/ui/dialog';
import { Input } from '../components/ui/field';
import { openPositions, POLL_INTERVAL_MS, positionDirection } from '../displayData';
import { positionKey } from '../components/PositionSnapshotTable';
import { directionTone, formatAutoTradeReason, formatLeverage, formatNumber, formatPercent, formatPrice, formatSide, formatTrend, formatUSDT, formatVolume, pnlColor } from '../formatters';
import { cn } from '../lib/cn';
import { getLanguage, t, useLanguage } from '../i18n';

type ContractCandidate = Record<string, unknown> & { scoreBreakdown?: { liquidity?: number } | null };
type PositionRow = Record<string, unknown>;
type CandidateWithPosition = ContractCandidate & { positions: PositionRow[]; rank: number };
type Candle = { timestamp: string; open: number | string; high: number | string; low: number | string; close: number | string; volume: number | string };
type LoadSection = 'contracts' | 'risk' | 'account' | 'orders' | 'positions';
type PlanRequest = { candidate: ContractCandidate; recommended: boolean };
type SortField = 'default' | 'price' | 'change';
type SortDir = 'asc' | 'desc';
const candlePeriods = [
  { label: '分钟', bar: '15m' },
  { label: '小时', bar: '1H' },
  { label: '日', bar: '1D' },
  { label: '周', bar: '1W' },
  { label: '月', bar: '1M' },
];

export function ContractCandidateList() {
  useLanguage();
  const notify = useNotify();
  const navigate = useNavigate();
  const [contracts, setContracts] = useState<ContractCandidate[]>([]);
  const [positions, setPositions] = useState<PositionRow[]>([]);
  const [risk, setRisk] = useState<Record<string, unknown>>();
  const [account, setAccount] = useState<Record<string, unknown>>();
  const [pendingCount, setPendingCount] = useState<number | null>(null);
  const [query, setQuery] = useState('');
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [planRequest, setPlanRequest] = useState<PlanRequest | null>(null);
  const [planning, setPlanning] = useState(false);
  const [scanOpen, setScanOpen] = useState(false);
  const [scanning, setScanning] = useState(false);
  const planningRef = useRef(false);
  const scanningRef = useRef(false);
  const [chartInstId, setChartInstId] = useState('');
  const [errors, setErrors] = useState<Partial<Record<LoadSection, string>>>({});
  const [lastUpdatedAt, setLastUpdatedAt] = useState<Date | null>(null);
  const [sortField, setSortField] = useState<SortField>('default');
  const [sortDir, setSortDir] = useState<SortDir>('asc');
  const inFlight = useRef<Promise<void> | null>(null);
  const closePosition = useClosePosition(refreshAfterMutation);

  function load() {
    if (inFlight.current) return inFlight.current;
    const request = loadSections().finally(() => {
      inFlight.current = null;
      setLoading(false);
    });
    inFlight.current = request;
    return request;
  }

  async function loadSections() {
    const [contractData, riskData, accountData, orderData, positionData] = await Promise.allSettled([
      quantApi.contractCandidates(),
      quantApi.riskStatus(),
      quantApi.accountSummary(),
      quantApi.pendingOrders(),
      quantApi.positions(),
    ]);

    const nextErrors: Partial<Record<LoadSection, string>> = {};
    function apply<T>(section: LoadSection, result: PromiseSettledResult<unknown>, fallback: string, accept: (value: T) => void, array = false) {
      if (result.status === 'rejected') {
        nextErrors[section] = result.reason instanceof Error ? result.reason.message : fallback;
      } else if (array ? Array.isArray(result.value) : result.value && typeof result.value === 'object' && !Array.isArray(result.value)) {
        accept(result.value as T);
      } else {
        nextErrors[section] = fallback;
      }
    }
    apply<ContractCandidate[]>('contracts', contractData, t('合约数据加载失败'), (value) => {
      setContracts(value);
      setLastUpdatedAt(new Date());
    }, true);
    apply<Record<string, unknown>>('risk', riskData, t('风控状态加载失败'), setRisk);
    apply<Record<string, unknown>>('account', accountData, t('账户数据加载失败'), setAccount);
    apply<unknown[]>('orders', orderData, t('待确认订单加载失败'), (value) => setPendingCount(value.length), true);
    apply<PositionRow[]>('positions', positionData, t('持仓加载失败'), setPositions, true);
    setErrors(nextErrors);
  }

  async function refresh() {
    setRefreshing(true);
    try {
      await Promise.all([load(), closePosition.refreshMode()]);
    } finally {
      setRefreshing(false);
    }
  }

  async function refreshAfterMutation() {
    // An active poll may have taken its snapshot before the mutation completed.
    if (inFlight.current) await inFlight.current;
    await load();
  }

  function planDisabledReason(candidate?: ContractCandidate) {
    if (errors.contracts) return t('候选数据暂不可用，请刷新后重试。');
    if (!candidate) return t('当前没有可生成交易方案的候选');
    if (candidate.action !== 'AUTO_TRADE_ALLOWED') {
      return formatAutoTradeReason(`candidate_action_not_auto_trade_allowed_${candidate.action || 'UNKNOWN'}`);
    }
    if (candidate.trendDirection !== 'BULLISH' && candidate.trendDirection !== 'BEARISH') {
      return t('候选方向不可用');
    }
    const leverage = Number(candidate.suggestedLeverage);
    if (!Number.isFinite(leverage) || leverage <= 0) {
      return t('候选杠杆不可用');
    }
    return closePosition.tradingMode ? '' : t('交易模式不可用');
  }

  async function createProgramPlan() {
    if (!planRequest || planningRef.current) return;
    const { candidate, recommended } = planRequest;
    const current = contracts.find((item) => item.instId === candidate.instId);
    const reason = planDisabledReason(current);
    if (reason || current?.trendDirection !== candidate.trendDirection || current?.suggestedLeverage !== candidate.suggestedLeverage) {
      notify(reason || t('候选方向或杠杆已更新，请重新确认。'), { type: 'warning' });
      setPlanRequest(null);
      return;
    }
    planningRef.current = true;
    setPlanning(true);
    try {
      if (await closePosition.refreshMode() !== closePosition.tradingMode) {
        notify(t('交易模式已变更，请重新确认'), { type: 'warning' });
        return;
      }
      const order = await quantApi.createPendingOrder(String(candidate.instId)) as Record<string, unknown>;
      notify(recommended
        ? `${t('推荐方案已创建：')}${String(order.instId)}${t('，请到待确认订单查看')}`
        : `${t('交易计划已创建：')}${String(order.instId)}${t('，请到待确认订单填写金额')}`, { type: 'success' });
      await refreshAfterMutation();
    } catch (error) {
      notify(error instanceof Error ? formatAutoTradeReason(error.message) : t('交易计划生成失败'), { type: 'error', multiLine: true });
    } finally {
      planningRef.current = false;
      setPlanning(false);
      setPlanRequest(null);
    }
  }

  async function scan() {
    if (scanningRef.current) return;
    scanningRef.current = true;
    setScanning(true);
    setScanOpen(false);
    try {
      const result = await quantApi.scanContracts() as { status?: string; message?: string };
      if (result?.status === 'SKIPPED') {
        notify(t('扫描已跳过：{reason}', { reason: formatAutoTradeReason(result.message) }), { type: 'warning', multiLine: true });
      } else if (result?.status !== 'SUCCESS') {
        throw new Error(result?.message || t('合约扫描失败'));
      }
    } catch (error) {
      notify(t('合约扫描失败：{reason}', {
        reason: error instanceof Error ? formatAutoTradeReason(error.message) : t('未知'),
      }), { type: 'error', multiLine: true });
    } finally {
      await refreshAfterMutation();
      scanningRef.current = false;
      setScanning(false);
    }
  }

  useEffect(() => {
    void load();
    const timer = window.setInterval(() => { void load(); }, POLL_INTERVAL_MS);
    return () => window.clearInterval(timer);
  }, []);

  const heldPositions = useMemo(() => openPositions(positions), [positions]);
  const candidateContracts = useMemo<CandidateWithPosition[]>(() => contracts.map((contract, index) => ({
    ...contract,
    rank: index + 1,
    positions: heldPositions.filter((position) => position.instId === contract.instId),
  })), [contracts, heldPositions]);

  const sorted = useMemo(() => {
    if (sortField === 'default') return candidateContracts;
    const dir = sortDir === 'asc' ? 1 : -1;
    return [...candidateContracts].sort((a, b) => {
      if (sortField === 'price') return (Number(a.lastPrice ?? 0) - Number(b.lastPrice ?? 0)) * dir;
      if (sortField === 'change') return (Number(a.changePercent24h ?? 0) - Number(b.changePercent24h ?? 0)) * dir;
      return 0;
    });
  }, [candidateContracts, sortField, sortDir]);

  const filtered = useMemo(() => {
    const text = query.trim().toLowerCase();
    if (!text) return sorted;
    return sorted.filter((item) => [item.instId, item.baseCurrency, item.trendDirection, ...item.positions.map(positionDirection)].some((value) => String(value ?? '').toLowerCase().includes(text)));
  }, [sorted, query]);

  const top = highestScore(contracts);
  const recommendation = contracts.find((candidate) => candidate.action === 'AUTO_TRADE_ALLOWED');
  const recommendationDisabledReason = planDisabledReason(recommendation);
  const totalPnl = heldPositions.reduce((sum, position) => sum + Number(position.unrealizedPnl ?? 0), 0);
  const sortLabel = sortField === 'default' ? t('默认排序') : sortField === 'change' ? `${t('涨幅')}${sortDir === 'asc' ? '↑' : '↓'}` : `${t('价格')}${sortDir === 'asc' ? '↑' : '↓'}`;

  return (
    <PageShell title={t('合约机会')}>
      <PageHeader
        title={t('合约机会')}
        subtitle={`${lastUpdatedAt ? `${t('行情刷新 ')}${lastUpdatedAt.toLocaleTimeString(getLanguage())}` : t('行情准备中')}${refreshing ? t(' · 更新中') : ''}`}
        onRefresh={() => void refresh()}
        actions={(
          <Button variant="ghost" disabled={scanning} aria-busy={scanning} onClick={() => setScanOpen(true)}>
            <RefreshCw size={14} className={scanning ? 'animate-spin' : undefined} />
            {scanning ? t('扫描中') : t('重新扫描')}
          </Button>
        )}
        refreshing={refreshing}
        filters={
          <>
            <Input className="h-8 w-full text-[13px] font-normal sm:w-56" value={query} placeholder={t('搜索合约')} aria-label={t('搜索合约')} onChange={(event) => setQuery(event.target.value)} />
            <Button variant="ghost" onClick={() => {
              if (sortField === 'default') { setSortField('change'); setSortDir('asc'); }
              else if (sortField === 'change') { if (sortDir === 'asc') setSortDir('desc'); else { setSortField('price'); setSortDir('asc'); } }
              else if (sortDir === 'asc') setSortDir('desc');
              else { setSortField('default'); setSortDir('asc'); }
            }}>{sortLabel}</Button>
            <span title={recommendationDisabledReason || undefined}>
              <Button variant="ghost" disabled={planning || Boolean(recommendationDisabledReason)}
                onClick={() => recommendation && setPlanRequest({ candidate: recommendation, recommended: true })}>
                {planning && planRequest?.recommended ? t('生成中') : t('生成推荐方案')}
              </Button>
              {recommendationDisabledReason && <span className="ml-2 text-[12px] text-muted">{recommendationDisabledReason}</span>}
            </span>
          </>
        }
      />
      <div className="mt-4 space-y-4">
        <TradingStatusStrip risk={risk} account={account} pendingCount={pendingCount} />
        <SectionError label={t('风控')} message={errors.risk} />
        <SectionError label={t('账户')} message={errors.account} />
        <SectionError label={t('待确认订单')} message={errors.orders} />
        <div className="grid grid-cols-2 items-baseline gap-6 sm:grid-cols-3">
          <Stat label={t('准入候选')} value={errors.contracts && !lastUpdatedAt ? t('不可用') : String(contracts.length)} hint={`${t('当前持仓 ')}${heldPositions.length}`} />
          <Stat label={t('最高分候选')} value={String(top?.instId ?? '--')} hint={`${formatTrend(top?.trendDirection)} ${formatNumber(top?.score, 0)}${t('分')}`} />
          <Stat label={t('持仓浮盈亏')} value={errors.positions && positions.length === 0 ? t('不可用') : formatUSDT(totalPnl)} color={pnlColor(totalPnl)} hint={t('OKX未实现盈亏')} />
        </div>
        <details className="rounded-lg border border-line bg-raised px-3 py-2 text-sm">
          <summary className="cursor-pointer font-medium">{t('合约如何入选')}</summary>
          <div className="mt-2 space-y-1 text-muted">
            <p>{t('系统先检查市值、24 小时振幅和实时盘口，再按已有等待意图、成交额和轮换名额选择合约做深度分析。')}</p>
            <p>{t('默认排序依次优先展示已有等待意图、当前可交易、等待触发和仅观察的合约。Agent 开仓前会独立检查交易条件。')} {t('同一档内按 V2 排名分 × 95% + 流动性原始分 × 5% 排序。')}</p>
            <p>{t('流动性原始分满分 100，成交额占 40%，点差与深度组合占 30%，盘口深度占 30%。')}</p>
          </div>
        </details>
        <SectionError label={t('当前持仓')} message={errors.positions} />
        <SectionError label={t('合约机会')} message={errors.contracts} />
        {loading ? <PanelState loading /> : filtered.length === 0 ? (
          errors.contracts ? null : <PanelState>{query.trim() && contracts.length ? t('没有匹配的合约') : t('当前没有满足数据准入条件的合约候选。')}</PanelState>
        ) : (
          <ul aria-label={t('合约机会')} className="grid grid-cols-1 gap-3 sm:grid-cols-2 xl:grid-cols-3 2xl:grid-cols-4">
            {filtered.map((contract) => {
              const direction = contract.positions.length === 1 ? positionDirection(contract.positions[0]) : contract.trendDirection;
              const tone = directionTone(direction);
              const positionPnl = contract.positions.reduce((sum, position) => sum + Number(position.unrealizedPnl ?? 0), 0);
              return (
                <li key={String(contract.instId)} className="min-w-0 rounded-xl border border-line bg-raised p-3">
                  <div className="flex items-baseline justify-between gap-2">
                    <button type="button" className="min-w-0 break-all text-left text-sm font-semibold hover:underline"
                      onClick={() => setChartInstId(String(contract.instId))}>
                      <span className="mr-2 text-xs tabular-nums text-muted">#{contract.rank}</span>{String(contract.instId)}
                    </button>
                    <span className={cn('shrink-0 text-xs', tone === 'success' && 'text-up', tone === 'error' && 'text-down')}>
                      {contract.positions.length === 1 ? formatSide(direction) : formatTrend(contract.trendDirection)}
                    </span>
                  </div>
                  <dl className="mt-3 grid grid-cols-2 gap-x-2 gap-y-2 text-xs tabular-nums">
                    <CardMetric label={t('最新价格')} value={formatPrice(contract.lastPrice)} />
                    <CardMetric label={t('24h 涨跌幅')} value={formatPercent(contract.changePercent24h)} color={pnlColor(contract.changePercent24h)} />
                    <CardMetric label={t('综合评分')} value={formatNumber(contract.score, 0)} />
                    <CardMetric label={t('流动性评分')} value={formatNumber(contract.scoreBreakdown?.liquidity, 0)} />
                    <CardMetric label={t('24h 成交额 (USDT)')} value={formatVolume(contract.volume24h)} />
                    <CardMetric label={t('建议杠杆')} value={formatLeverage(contract.suggestedLeverage)} />
                  </dl>
                  <div className="mt-3 flex flex-wrap items-center justify-between gap-2 border-t border-line pt-2">
                    <span className="text-xs text-muted" style={{ color: contract.positions.length ? pnlColor(positionPnl) : undefined }}>
                      {contract.positions.length ? `${t('未实现盈亏')} ${formatUSDT(positionPnl)}` : t('未持仓')}
                    </span>
                    {contract.positions.map((position) => (
                      <ClosePositionButton key={positionKey(position)} disabledReason={closePosition.disabledReason}
                        loading={closePosition.loading} onClick={() => closePosition.select(position)}
                        label={`${t('平仓')} · ${formatSide(positionDirection(position))} · ${formatSide(position.marginMode)}`} />
                    ))}
                    <Button variant="primary" onClick={() => navigate(`/agents?createSymbol=${encodeURIComponent(String(contract.instId))}`)}>
                      {t('创建 Agent')}
                    </Button>
                  </div>
                </li>
              );
            })}
          </ul>
        )}
      </div>
      <CandleDialog instId={chartInstId} open={Boolean(chartInstId)} onClose={() => setChartInstId('')} />
      <ClosePositionDialog {...closePosition.dialog} />
      {planRequest && <ConfirmDialog
        open
        title={t('确认生成待确认订单')}
        tone={closePosition.tradingMode === 'LIVE' ? 'warning' : 'primary'}
        content={(
          <div className="space-y-1">
            <p>{t('合约')} · {String(planRequest.candidate.instId)}</p>
            <p>{t('候选方向')} · {formatSide(planRequest.candidate.trendDirection === 'BULLISH' ? 'long' : 'short')}</p>
            <p>{t('建议杠杆')} · {formatLeverage(planRequest.candidate.suggestedLeverage)}</p>
            <p>{t('交易模式')} · {tradingModeLabel(closePosition.tradingMode)}</p>
            <p>{t('实际方向和杠杆以生成后的待确认订单为准。')}</p>
          </div>
        )}
        confirmLabel={planning ? t('生成中') : t('确认')}
        cancelLabel={t('返回')}
        pending={planning}
        onConfirm={() => void createProgramPlan()}
        onClose={() => setPlanRequest(null)}
      />}
      <ConfirmDialog
        open={scanOpen}
        title={t('重新扫描')}
        content={t('扫描会触发自动交易评估。启用自动交易且满足下单条件时，后端可能按当前交易模式提交订单。')}
        confirmLabel={t('重新扫描')}
        cancelLabel={t('返回')}
        tone="warning"
        onConfirm={() => void scan()}
        onClose={() => setScanOpen(false)}
      />
    </PageShell>
  );
}

function highestScore(candidates: ContractCandidate[]) {
  return candidates.reduce<ContractCandidate | undefined>((best, candidate) => {
    const score = Number(candidate.score ?? NaN);
    if (!Number.isFinite(score)) return best;
    return !best || score > Number(best.score) ? candidate : best;
  }, undefined);
}

function SectionError({ label, message }: { label: string; message?: string }) {
  return message ? <Alert severity="error">{label} · {message}</Alert> : null;
}

function CardMetric({ label, value, color }: { label: string; value: string; color?: string }) {
  return <div><dt className="text-muted">{label}</dt><dd className="font-medium" style={{ color }}>{value}</dd></div>;
}

function Stat({ label, value, hint, color }: { label: string; value: string; hint?: string; color?: string }) {
  return (
    <div>
      <div className="text-[12px] font-medium text-muted">{label}</div>
      <div className="mt-1 break-all text-[22px] font-medium leading-7 tracking-[-0.03em] tabular-nums" style={color ? { color } : undefined}>{value}</div>
      {hint ? <div className="mt-1 text-[12px] text-faint">{hint}</div> : null}
    </div>
  );
}

function CandleDialog({ instId, open, onClose }: { instId: string; open: boolean; onClose: () => void }) {
  useLanguage();
  const notify = useNotify();
  const [bar, setBar] = useState('15m');
  const [candles, setCandles] = useState<Candle[]>([]);
  const [loading, setLoading] = useState(false);
  useEffect(() => {
    if (!open || !instId) return;
    let active = true;
    let firstLoad = true;
    let requestRunning = false;
    async function loadCandles() {
      if (requestRunning) return;
      requestRunning = true;
      if (firstLoad) setLoading(true);
      try {
        const data = await quantApi.contractCandles(instId, bar);
        if (active) setCandles(Array.isArray(data) ? data as Candle[] : []);
      } catch (error) {
        if (active) {
          notify(error instanceof Error ? error.message : t('K线加载失败'), { type: 'error' });
          setCandles([]);
        }
      } finally {
        requestRunning = false;
        if (active) { setLoading(false); firstLoad = false; }
      }
    }
    void loadCandles();
    const timer = window.setInterval(() => void loadCandles(), 5000);
    return () => { active = false; window.clearInterval(timer); };
  }, [bar, instId, notify, open]);
  const positive = candles.length >= 2 && Number(candles[candles.length - 1].close) >= Number(candles[0].open);
  return (
    <Dialog open={open} onOpenChange={(next) => { if (!next) onClose(); }}>
      <DialogContent title={`${instId} ${t('K线图')}`} description={loading || candles.length < 2 ? undefined : positive ? t('多头结构更明显') : t('空头结构更明显')} className="w-[min(960px,calc(100vw-32px))]">
        <div className="mb-3 flex flex-wrap gap-2" aria-label={t('K线周期')}>
          {candlePeriods.map((period) => (
            <button key={period.bar} type="button" className={cn('h-8 rounded-lg px-3 text-[13px]', bar === period.bar ? 'bg-accent-soft text-accent-ink' : 'text-muted')} onClick={() => setBar(period.bar)}>{t(period.label)}</button>
          ))}
        </div>
        {loading ? <PanelState loading /> : <MarketChart key={instId + bar} interval={bar} trend
          bars={candles.map(c => ({ ts: Date.parse(c.timestamp), o: Number(c.open), h: Number(c.high),
            l: Number(c.low), c: Number(c.close), vol: Number(c.volume) }))} />}
      </DialogContent>
    </Dialog>
  );
}
