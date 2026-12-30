import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useNotify } from 'react-admin';
import { Link } from 'react-router-dom';
import { quantApi } from '../api/quantApi';
import { quantFetch } from '../api/http';
import { CalendarDays } from 'lucide-react';
import { SettledProfitCalendar, type SettledProfit } from '../components/SettledProfitCalendar';
import { ClosePositionDialog, useClosePosition } from '../components/ClosePositionDialog';
import { PageHeader, PageShell } from '../components/PageShell';
import { PanelState } from '../components/PanelState';
import { PositionSnapshotTable } from '../components/PositionSnapshotTable';
import { StatusChip } from '../components/StatusChip';
import { TradingStatusStrip } from '../components/TradingStatusStrip';
import { Alert } from '../components/ui/alert';
import { hasAccountBalance, openPositions, POLL_INTERVAL_MS } from '../displayData';
import { formatLeverage, formatNumber, formatPercent, formatPrice, formatStatus, formatUSDT, pnlColor } from '../formatters';
import { cn } from '../lib/cn';
import { getLanguage, t, useLanguage } from '../i18n';

type DashboardState = {
  risk?: Record<string, unknown>;
  account?: Record<string, unknown>;
  profit?: Record<string, unknown>;
  settled?: SettledProfit;
  settledError?: string;
  contracts?: Record<string, unknown>[];
  orders?: Record<string, unknown>[];
  positions?: Record<string, unknown>[];
  coreDataError?: boolean;
  positionsError?: string;
  contractsError?: string;
  ordersError?: string;
  profitError?: string;
  fxRate?: Record<string, unknown>;
  fxRateError?: string;
  okxBound?: boolean;
  llmConfigured?: boolean;
};

export function Dashboard() {
  useLanguage();
  const notify = useNotify();
  const [loading, setLoading] = useState(true);
  const [calendarOpen, setCalendarOpen] = useState(false);
  const [assetCurrency, setAssetCurrency] = useState<'USDT' | 'RMB'>('USDT');
  const [state, setState] = useState<DashboardState>({});

  const loadRunning = useRef(false);
  const [refreshing, setRefreshing] = useState(false);
  const closePosition = useClosePosition(() => load('manual'));

  async function load(source: 'initial' | 'poll' | 'manual') {
    if (loadRunning.current) return;
    loadRunning.current = true;
    if (source === 'manual') setRefreshing(true);
    try {
      const [riskResult, accountResult, profitResult, contractResult, orderResult, fxRateResult, positionResult, bindingResult, llmStatusResult, settledResult] = await Promise.allSettled([
        quantApi.riskStatus(),
        quantApi.accountSummary(),
        quantApi.autoTradeProfitSummary(),
        quantApi.contractCandidates(),
        quantApi.pendingOrders(),
        quantApi.fxRate('USD', 'CNY'),
        quantApi.positions(),
        quantApi.accountBindingStatus(),
        quantApi.llmProfileStatus(),
        quantFetch<SettledProfit>('/auto-trade/profit/settled'),
      ]);
      const positionData = positionResult.status === 'fulfilled' ? positionResult.value : undefined;
      const positions = Array.isArray(positionData) ? openPositions(positionData) : undefined;
      const positionsError = positionResult.status === 'rejected'
        ? (positionResult.reason instanceof Error ? positionResult.reason.message : t('持仓接口调用失败'))
        : Array.isArray(positionData) ? '' : t('持仓响应格式异常');
      const contractsError = contractResult.status === 'rejected'
        ? (contractResult.reason instanceof Error ? contractResult.reason.message : t('合约机会池加载失败'))
        : Array.isArray(contractResult.value) ? '' : t('合约机会响应格式异常');
      const ordersError = orderResult.status === 'rejected'
        ? (orderResult.reason instanceof Error ? orderResult.reason.message : t('待确认订单加载失败'))
        : Array.isArray(orderResult.value) ? '' : t('待确认订单响应格式异常');
      const profitError = profitResult.status === 'rejected'
        ? (profitResult.reason instanceof Error ? profitResult.reason.message : t('自动交易收益加载失败'))
        : '';
      const fxRateError = fxRateResult.status === 'rejected'
        ? (fxRateResult.reason instanceof Error ? fxRateResult.reason.message : t('汇率加载失败'))
        : '';
      const fxRate = fxRateResult.status === 'fulfilled' ? fxRateResult.value as Record<string, unknown> : undefined;
      if (fxRateResult.status === 'fulfilled' && (!Number.isFinite(Number(fxRate?.rate)) || Number(fxRate?.rate) <= 0)) setAssetCurrency('USDT');
      setState((previous) => ({
        risk: riskResult.status === 'fulfilled' ? riskResult.value as Record<string, unknown> : previous.risk,
        account: accountResult.status === 'fulfilled' ? accountResult.value as Record<string, unknown> : previous.account,
        settled: settledResult.status === 'fulfilled' ? settledResult.value : previous.settled,
        settledError: settledResult.status === 'rejected' ? t('系统已结算盈亏刷新失败') : undefined,
        profit: profitResult.status === 'fulfilled' ? profitResult.value as Record<string, unknown> : previous.profit,
        fxRate: fxRateResult.status === 'fulfilled' ? fxRate : previous.fxRate,
        contracts: contractResult.status === 'fulfilled' && Array.isArray(contractResult.value) ? contractResult.value : previous.contracts,
        orders: orderResult.status === 'fulfilled' && Array.isArray(orderResult.value) ? orderResult.value : previous.orders,
        positions: positions ?? previous.positions,
        coreDataError: riskResult.status === 'rejected' || accountResult.status === 'rejected',
        positionsError,
        contractsError,
        ordersError,
        profitError,
        fxRateError,
        okxBound: bindingResult.status === 'fulfilled'
          ? Boolean((bindingResult.value as { bound?: boolean } | null)?.bound)
          : previous.okxBound,
        llmConfigured: llmStatusResult.status === 'fulfilled'
          ? Boolean((llmStatusResult.value as { configured?: boolean } | null)?.configured)
          : previous.llmConfigured,
      }));
    } catch (error) {
      if (source !== 'poll') notify(error instanceof Error ? error.message : t('加载总览失败'), { type: 'error' });
    } finally {
      loadRunning.current = false;
      setLoading(false);
      setRefreshing(false);
    }
  }

  useEffect(() => {
    let timer: number | undefined;
    function schedule() {
      window.clearInterval(timer);
      if (document.visibilityState === 'visible') {
        timer = window.setInterval(() => { void load('poll'); }, POLL_INTERVAL_MS);
      }
    }
    function onVisibilityChange() {
      schedule();
      if (document.visibilityState === 'visible') void load('poll');
    }
    void load('initial');
    schedule();
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, []);

  if (loading) {
    return (
      <PageShell title={t('总览')}>
        <PageHeader title={t('总览')} subtitle={t('正在同步 OKX 账户、风险状态、候选合约和待确认订单。')} />
        <PanelState loading className="mt-8" />
      </PageShell>
    );
  }

  const accountMode = String(state.account?.mode ?? 'UNKNOWN');
  const accountMessage = String(state.account?.message ?? '');
  const balanceAvailable = hasAccountBalance(accountMode);
  const availableBalance = state.account?.availableBalance;
  const positionCount = accountMode === 'OKX_UNBOUND' ? null : state.positions?.length;
  const pendingCount = state.orders?.length;
  const topContracts = state.contracts?.slice(0, 4) ?? [];
  const fxRateAvailable = Number.isFinite(Number(state.fxRate?.rate)) && Number(state.fxRate?.rate) > 0;
  const formatAsset = (value: unknown) => formatAssetMoney(value, assetCurrency, state.fxRate);
  const formatSettled = (amount: number) => assetCurrency === 'RMB'
    ? formatAsset(amount) : `$${formatNumber(amount, 12)}`;
  const settled = state.settled;
  const risk = state.risk ?? {};

  return (
    <PageShell title={t('总览')}>
      <PageHeader
        title={t('总览')}
        subtitle={t('OKX 账户权益、风控诊断、实时持仓与交易机会总览。')}
        status={<StatusChip value={accountMode} />}
        actions={
          <div className="flex rounded-lg border border-line bg-sunken p-0.5">
            {(['USDT', 'RMB'] as const).map((value) => (
              <button
                key={value}
                type="button"
                disabled={value === 'RMB' && !fxRateAvailable}
                className={cn(
                  'h-[28px] min-w-12 rounded-md px-2.5 font-sans text-[12px] font-medium transition-colors',
                  assetCurrency === value ? 'bg-raised text-ink shadow-sm' : 'text-muted hover:text-ink',
                )}
                onClick={() => {
                  if (value === 'RMB' && !fxRateAvailable) {
                    setAssetCurrency('USDT');
                    notify(t('人民币汇率不可用，已回退 USDT 显示。'), { type: 'warning' });
                    return;
                  }
                  setAssetCurrency(value);
                }}
              >
                {value === 'RMB' ? t('人民币（估算）') : value}
              </button>
            ))}
          </div>
        }
        onRefresh={() => { void load('manual'); void closePosition.refreshMode(); }}
        refreshing={refreshing}
      />

      <div className="mt-4 space-y-2">
        {state.okxBound === false || state.llmConfigured === false ? (
          <div className="rounded-xl border border-line bg-field p-4">
            <div className="text-[14px] font-semibold text-ink">{t('完成初始化配置即可开启个人交易 Agent')}</div>
            <p className="mt-1 text-[13px] text-muted">
              {t('平台按账号严格隔离密钥与交易记录。请先完成以下两项个人配置：')}
            </p>
            <div className="mt-3 flex flex-wrap gap-3">
              <Link
                to="/account-binding"
                className={cn(
                  'inline-flex items-center gap-2 rounded-lg border px-3 py-1.5 text-[13px] font-medium transition-colors',
                  state.okxBound
                    ? 'border-line bg-sunken text-muted'
                    : 'border-accent/40 bg-accent-soft text-accent-ink hover:border-accent',
                )}
              >
                <span>{state.okxBound ? '✓' : '1.'}</span>
                <span>{state.okxBound ? t('OKX 密钥已绑定') : t('去绑定 OKX API 密钥')}</span>
              </Link>
              <Link
                to="/llm-settings"
                className={cn(
                  'inline-flex items-center gap-2 rounded-lg border px-3 py-1.5 text-[13px] font-medium transition-colors',
                  state.llmConfigured
                    ? 'border-line bg-sunken text-muted'
                    : 'border-accent/40 bg-accent-soft text-accent-ink hover:border-accent',
                )}
              >
                <span>{state.llmConfigured ? '✓' : '2.'}</span>
                <span>{state.llmConfigured ? t('大模型 API 已配置') : t('去配置个人大模型 API')}</span>
              </Link>
            </div>
          </div>
        ) : null}
        {accountMode === 'OKX_UNBOUND' ? <Alert severity="warning">{t('尚未绑定OKX API，余额和持仓不会返回真实数据。')}</Alert> : null}
        {accountMode === 'OKX_EMPTY' ? <Alert severity="info">{t('OKX已返回成功响应，但账户余额数据为空。')}</Alert> : null}
        {state.coreDataError ? <Alert severity="warning">{t('核心账户或风控数据加载失败，请检查后端服务。')}</Alert> : null}
        {accountMode === 'OKX_ERROR' ? <Alert severity="error">{t('OKX账户接口异常：')}{accountMessage || t('请检查API权限、IP白名单和Passphrase。')}</Alert> : null}
        {state.contractsError ? <Alert severity="warning">{t('OKX合约机会池暂不可用：')}{state.contractsError}</Alert> : null}
        {state.ordersError ? <Alert severity="warning">{t('待确认订单暂不可用：')}{state.ordersError}</Alert> : null}
        {state.profitError ? <Alert severity="warning">{t('自动交易收益暂不可用：')}{state.profitError}</Alert> : null}
        {state.fxRateError ? <Alert severity="warning">{fxRateAvailable ? `${t('人民币（估算）')} · ` : t('人民币汇率不可用，已回退 USDT：')}{state.fxRateError}</Alert> : null}
        {assetCurrency === 'RMB' && fxRateAvailable ? (
          <Alert severity="info">
            {t('人民币估算采用')} {String(state.fxRate?.source ?? 'CONFIGURED')} {t('汇率 USD/CNY=')}{formatNumber(state.fxRate?.rate, 4)}
            {state.fxRate?.updatedAt ? `${t('，更新时间 ')}${String(state.fxRate.updatedAt)}` : ''}
          </Alert>
        ) : null}
        {state.settledError ? <Alert severity="warning">{state.settledError}</Alert> : null}
        {settled && settled.awaitingSettlement > 0 ? <Alert severity="info">{t('有 {count} 笔已平仓交易等待净盈亏对账。', { count: settled.awaitingSettlement })}</Alert> : null}
        <TradingStatusStrip risk={risk} account={state.account ?? {}} pendingCount={pendingCount ?? null} />
      </div>

      {/* Top Trading Account KPI Panel Grid: Mobile 2-col, iPad 3-col, Desktop 5-col */}
      <div className="mt-4 grid grid-cols-2 gap-2.5 sm:grid-cols-3 sm:gap-3 xl:grid-cols-5">
        <div className="col-span-2 rounded-xl border border-line-strong bg-raised p-3.5 sm:col-span-1 sm:p-4">
          <Label>{t('账户总权益')}</Label>
          <Figure lead>{balanceAvailable ? formatAsset(state.account?.equity) : t('不可用')}</Figure>
        </div>
        <div className="rounded-xl border border-line bg-raised p-3.5 sm:p-4">
          <Label>{t('可用余额')}</Label>
          <Figure>{balanceAvailable && availableBalance != null ? formatAsset(availableBalance) : t('不可用')}</Figure>
        </div>
        <div className="rounded-xl border border-line bg-raised p-3.5 sm:p-4">
          <Label>{t('今日盈亏')}</Label>
          <Figure tone={toneOf(settled?.todayNetUsdt)}>{settled ? formatSettled(settled.todayNetUsdt) : t('不可用')}</Figure>
        </div>
        <button
          type="button"
          className="group rounded-xl border border-line bg-raised p-3.5 text-left transition-colors hover:border-accent/40 sm:p-4"
          disabled={!settled}
          aria-haspopup="dialog"
          onClick={() => setCalendarOpen(true)}
        >
          <span className="flex items-center justify-between gap-1 text-[12px] font-medium leading-4 text-muted group-hover:text-accent-ink">
            <span>{t('总盈亏')}</span>
            <CalendarDays size={13} aria-hidden />
          </span>
          <Figure tone={toneOf(settled?.totalNetUsdt)}>{settled ? formatSettled(settled.totalNetUsdt) : t('不可用')}</Figure>
        </button>
        <div className="rounded-xl border border-line bg-raised p-3.5 sm:p-4">
          <Label>{t('当前持仓')}</Label>
          <Figure>{positionCount ?? t('不可用')}</Figure>
        </div>
      </div>
      {calendarOpen && settled ? <SettledProfitCalendar profit={settled} formatAmount={formatSettled} onClose={() => setCalendarOpen(false)} /> : null}

      {/* Compact Risk & Settlement Telemetry Strip */}
      <div className="mt-3 rounded-xl border border-line bg-raised/70 px-3.5 py-2.5 sm:px-4">
        <div className="flex flex-wrap items-center gap-x-5 gap-y-1.5 text-[12px] leading-5 text-muted">
          <span>{t('风控')} <b className={risk.passed === true ? 'text-up' : risk.passed === false ? 'text-down' : 'text-muted'}>{risk.passed === false ? t('未通过') : risk.passed === true ? t('通过') : t('未知')}</b></span>
          <span>{t('等级')} <b className="font-medium text-ink">{formatStatus(risk.riskLevel)}</b></span>
          <span>{t('建议杠杆')} <b className="font-mono font-medium tabular-nums text-ink">{formatLeverage(risk.adjustedLeverage)}</b></span>
          <span>{t('单笔亏损')} <b className="font-mono font-medium tabular-nums text-ink">{formatUSDT(risk.maxLossAmount)}</b></span>
          <span>{t('检查时间')} <b className="font-mono font-medium tabular-nums text-ink">{formatCheckTime(risk.createdAt)}</b></span>
          <span className="hidden h-3 w-px bg-line-strong lg:inline-block" aria-hidden="true" />
          <Mini label={t('已实现毛收益')} value={formatAsset(state.profit?.grossRealizedPnlUsdt)} />
          <Mini label={t('交易手续费')} value={formatAsset(state.profit?.tradingFeesUsdt)} color={pnlColor(state.profit?.tradingFeesUsdt)} />
          <Mini label={t('资金费')} value={formatAsset(state.profit?.fundingUsdt)} color={pnlColor(state.profit?.fundingUsdt)} />
          <Mini label={t('预算收益率')} value={formatPercent(state.profit?.budgetRoiPct)} />
          <Mini label={t('合约机会')} value={state.contracts ? String(state.contracts.length) : t('不可用')} />
        </div>
      </div>
      {risk.rejectReason ? <Alert className="mt-3" severity={risk.passed === false ? 'error' : 'warning'}>{String(risk.rejectReason)}</Alert> : null}

      {/* Main Trading Workspace Grid: Positions Primary + Risk & Pending Sidebar */}
      <section className="mt-4 grid items-start gap-4 lg:grid-cols-[minmax(0,1.45fr)_minmax(290px,0.75fr)]">
        <div className="min-w-0 rounded-xl border border-line bg-raised p-4">
          <div className="mb-3 flex items-center justify-between gap-2">
            <h2 className="text-[14px] font-semibold text-ink">{t('持仓与PnL')}</h2>
            <Link to="/positions" className="text-[12px] font-medium text-accent-ink hover:underline">{t('当前持仓')}</Link>
          </div>
          {state.positionsError ? <Alert severity="error">{t('持仓不可用，不代表账户空仓：')}{state.positionsError}</Alert> : null}
          {state.positions ? (
            <PositionSnapshotTable
              positions={state.positions}
              closing={closePosition.loading}
              closeDisabledReason={closePosition.disabledReason}
              onClosePosition={closePosition.select}
            />
          ) : null}
        </div>

        <div className="min-w-0 space-y-4">
          <div className="rounded-xl border border-line bg-raised p-4">
            <h2 className="mb-2 text-[14px] font-semibold text-ink">{t('风控解释')}</h2>
            <RiskRule label={t('账户模式')} value={formatStatus(accountMode)} />
            <RiskRule label={t('风控状态')} value={<StatusChip value={risk.passed as boolean | undefined} />} />
            <RiskRule label={t('风险等级')} value={formatStatus(risk.riskLevel)} />
            <RiskRule label={t('建议杠杆')} value={formatLeverage(risk.adjustedLeverage)} />
            <RiskRule label={t('最大单笔亏损')} value={formatUSDT(risk.maxLossAmount)} />
            <RiskRule label={t('拒绝原因')} value={String(risk.rejectReason ?? t('无拦截'))} />
          </div>

          <div className="rounded-xl border border-line bg-raised p-4">
            <div className="mb-2 flex items-center justify-between gap-2">
              <h2 className="text-[14px] font-semibold text-ink">{t('待处理动作')}</h2>
              <Link to="/pendingOrders" className="text-[12px] font-medium text-accent-ink hover:underline">{t('待确认订单')}</Link>
            </div>
            {pendingCount == null ? <p className="text-[13px] text-muted">{t('待确认订单不可用。')}</p> : pendingCount === 0 ? <p className="text-[13px] text-muted">{t('当前没有待确认订单。')}</p> : (
              <div>
                {state.orders?.slice(0, 5).map((order) => (
                  <Link key={String(order.id)} to="/pendingOrders" className="flex flex-col gap-1 border-t border-line py-2.5 text-[12px] transition-colors hover:bg-sunken/70">
                    <div className="flex items-center justify-between gap-2">
                      <b className="font-mono font-semibold text-ink">{String(order.instId ?? '-')}</b>
                      <span className="text-muted">{formatStatus(order.status)}</span>
                    </div>
                    <span className="font-mono text-[11px] tabular-nums text-muted">{String(order.leverage ?? '-')}{t('x · 止损')} {formatPrice(order.stopLossPrice)}</span>
                  </Link>
                ))}
              </div>
            )}
          </div>
        </div>
      </section>

      {/* OKX Opportunity Ticker Panel */}
      <section className="mt-4 rounded-xl border border-line bg-raised p-4">
        <div className="mb-3 flex items-center justify-between gap-2">
          <h2 className="text-[14px] font-semibold text-ink">{t('OKX机会池')}</h2>
          <Link to="/contractCandidates" className="text-[12px] font-medium text-accent-ink hover:underline">{t('OKX合约')}</Link>
        </div>
        {topContracts.length === 0 ? (
          <p className="text-[13px] text-muted">{state.contracts ? t('暂无合约机会。可以在 OKX合约 页面刷新扫描。') : t('合约机会数据不可用。')}</p>
        ) : (
          <div className="grid gap-2.5 sm:grid-cols-2 xl:grid-cols-4">
            {topContracts.map((contract) => {
              const change = Number(contract.changePercent24h);
              const positive = Number.isFinite(change) && change >= 0;
              return (
                <Link
                  key={String(contract.instId)}
                  to="/contractCandidates"
                  className="block rounded-lg border border-line bg-canvas/70 p-3 transition-colors hover:border-accent/40 hover:bg-sunken/60"
                >
                  <div className="flex items-center justify-between gap-2">
                    <b className="truncate font-mono text-[13px] font-semibold text-ink">{String(contract.instId ?? '-')}</b>
                    <span className={cn('rounded px-1.5 py-0.5 font-mono text-[11px] font-semibold tabular-nums', positive ? 'bg-up-soft text-up' : 'bg-down-soft text-down')}>
                      {formatPercent(contract.changePercent24h)}
                    </span>
                  </div>
                  <div className="mt-2 font-mono text-[16px] font-semibold tabular-nums text-ink">{formatPrice(contract.lastPrice)}</div>
                  <div className="mt-1.5 flex items-center justify-between text-[11px] tabular-nums text-muted">
                    <span>{t('评分')} <b className="text-ink">{formatNumber(contract.score, 0)}</b></span>
                    <span className="font-mono">{formatLeverage(contract.suggestedLeverage)}</span>
                  </div>
                </Link>
              );
            })}
          </div>
        )}
      </section>
      <ClosePositionDialog {...closePosition.dialog} />
    </PageShell>
  );
}

function RiskRule({ label, value }: { label: string; value: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-t border-line py-2 text-[12px]">
      <span className="text-muted">{label}</span>
      <b className="text-right font-mono font-medium tabular-nums text-ink">{value}</b>
    </div>
  );
}

function Label({ children }: { children: string }) {
  return <div className="text-[12px] font-medium leading-4 text-muted">{children}</div>;
}

function Figure({ children, lead = false, tone }: { children: string | number; lead?: boolean; tone?: 'up' | 'down' }) {
  return (
    <div className={cn('mt-1 truncate font-mono tabular-nums tracking-[-0.025em]', lead ? 'text-[22px] font-semibold leading-7 sm:text-[26px] sm:leading-8' : 'text-[17px] font-semibold leading-6 sm:text-[20px] sm:leading-7', tone === 'up' && 'text-up', tone === 'down' && 'text-down')}>
      {children}
    </div>
  );
}

function Mini({ label, value, color }: { label: string; value: string; color?: string }) {
  return <span>{label} <b className="font-mono font-medium tabular-nums text-ink" style={color ? { color } : undefined}>{value}</b></span>;
}

function toneOf(value: unknown): 'up' | 'down' | undefined {
  if (value == null || value === '') return undefined;
  const number = Number(value);
  if (!Number.isFinite(number) || number === 0) return undefined;
  return number > 0 ? 'up' : 'down';
}

function formatAssetMoney(value: unknown, currency: 'USDT' | 'RMB', fxRate?: Record<string, unknown>) {
  if (value == null || value === '') return '-';
  const number = Number(value);
  if (!Number.isFinite(number)) return '-';
  if (currency === 'RMB') {
    const rate = Number(fxRate?.rate);
    if (Number.isFinite(rate) && rate > 0) return t('约 ¥{amount}', { amount: formatNumber(number * rate, 2) });
  }
  return formatUSDT(number);
}

function formatCheckTime(value: unknown) {
  if (typeof value !== 'string' && typeof value !== 'number') return '-';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? '-' : date.toLocaleTimeString(getLanguage(), {
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
}
