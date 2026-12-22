import { AgentKlineChart, type AgentCandlePayload, type CandleInterval } from '../components/AgentKlineChart';
import { AgentTradeDetails, type AgentTradeRecord } from '../components/AgentTradeDetails';
import { AgentRunDetails, type AgentRun } from '../components/AgentRunDetails';
import { BookOpen, Bot, Clock, Pause, Pin, Play, Plus, ShieldCheck, Sliders, Sparkles, Terminal, Trash2, X, Zap } from 'lucide-react';
import { createContext, type FormEvent, type ReactNode, useContext, useEffect, useRef, useState } from 'react';
import { useNotify } from 'react-admin';
import { useSearchParams } from 'react-router-dom';
import { quantApi, type ExitOverrides } from '../api/quantApi';
import { ExitPolicyEditor } from '../components/ExitPolicyEditor';
import { BrandMark } from '../components/BrandMark';
import { PageHeader, PageShell } from '../components/PageShell';
import { PanelState } from '../components/PanelState';
import { Button } from '../components/ui/button';
import { ConfirmDialog } from '../components/ui/confirm-dialog';
import { Field, Input } from '../components/ui/field';
import { t, useLanguage } from '../i18n';
import { cn } from '../lib/cn';

type TradingAgent = {
  id: number;
  name: string;
  templateCode: string;
  status: 'PAUSED' | 'RUNNING' | 'ERROR_STOPPED';
  runMode: 'PAPER' | 'MANUAL_CONFIRM' | 'AUTO';
  llmProfileId?: number | null;
  allocatedBudgetUsdt: number;
  maxOpenPositions: number;
  maxLeverage: number;
  minTotalScore: number;
  minFinalRankScore: number;
  maxDailyLossPct: number;
  directionPreference: 'BOTH' | 'LONG_ONLY' | 'SHORT_ONLY';
  symbolWhitelist: string;
  symbolBlacklist: string;
  systemPrompt: string;
  toolCallingEnabled?: boolean;
  evalIntervalMinutes?: number;
  versionNo: number;
  lastDecision?: string | null;
  lastSummary?: string | null;
  lastErrorCode?: string | null;
  lastRunAt?: string | null;
  mode?: string | null;
  activeSymbol?: string | null;
  exitPolicyOverrides?: ExitOverrides;
  cumulativeRealizedPnlUsdt?: number | null;
  cumulativeFeeUsdt?: number | null;
  currentEquityUsdt?: number | null;
  nextOrderMarginUsdt?: number | null;
  tpPct?: number | null;
  slPct?: number | null;
  startedAt?: string | null;
  nextTradeAt?: string | null;
  activePositionSide?: string | null;
  activeEntryPrice?: number | null;
  activeContractSize?: number | null;
  activeMarginUsdt?: number | null;
};

const memorySourceLabels: Record<string, string> = {
  MANUAL: '手动',
  MANUAL_REFLECT: '手动复盘',
  AUTO_CLOSE_AI: '自动复盘·AI',
  AUTO_CLOSE_RULE: '自动复盘·规则',
};

type AgentMemory = {
  id: number;
  agentId: number;
  memoryType: string;
  source?: string | null;
  tradeMode?: string | null;
  instId?: string | null;
  content: string;
  pinned: boolean;
  enabled: boolean;
  updatedAt: string;
};

type AgentFormState = {
  exitPolicyOverrides: ExitOverrides;
  id: number | null;
  name: string;
  symbol: string;
  runMode: 'PAPER' | 'MANUAL_CONFIRM' | 'AUTO';
  allocatedBudgetUsdt: string;
  maxLeverage: string;
  llmProfileId?: number | null;
  directionPreference: 'BOTH' | 'LONG_ONLY' | 'SHORT_ONLY';
};

function defaultSingleSymbolForm(): AgentFormState {
  return {
    id: null,
    name: 'BTC 实时单币 Agent',
    exitPolicyOverrides: {},
    symbol: 'BTC-USDT-SWAP',
    runMode: 'AUTO',
    allocatedBudgetUsdt: '50',
    maxLeverage: '20',
    directionPreference: 'BOTH',
  };
}

export function AgentsPage() {
  useLanguage();
  const notify = useNotify();
  const [searchParams, setSearchParams] = useSearchParams();
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [loadingExitReport, setLoadingExitReport] = useState(false);
  const [runningId, setRunningId] = useState<number | null>(null);
  const [agents, setAgents] = useState<TradingAgent[]>([]);
  const [wsStatus, setWsStatus] = useState<{ state?: string; reason?: string }>({});
  const [editorOpen, setEditorOpen] = useState(false);
  const [form, setForm] = useState<AgentFormState>(() => defaultSingleSymbolForm());
  const [selectedTraceAgent, setSelectedTraceAgent] = useState<TradingAgent | null>(null);
  const [runs, setRuns] = useState<AgentRun[]>([]);
  const runsRequest = useRef(0);
  const [runsError, setRunsError] = useState(false);
  const [loadingRuns, setLoadingRuns] = useState(false);
  const [selectedMemoryAgent, setSelectedMemoryAgent] = useState<TradingAgent | null>(null);
  const [memories, setMemories] = useState<AgentMemory[]>([]);
  const [loadingMemories, setLoadingMemories] = useState(false);
  const [selectedTradeAgent, setSelectedTradeAgent] = useState<TradingAgent | null>(null);
  const [tradeRecords, setTradeRecords] = useState<AgentTradeRecord[]>([]);
  const tradesRequest = useRef(0);
  const [tradesError, setTradesError] = useState(false);
  const [loadingTrades, setLoadingTrades] = useState(false);
  const [candlesByAgent, setCandlesByAgent] = useState<Record<number, {
    selectedBar: CandleInterval;
    data?: AgentCandlePayload;
    openTrade?: AgentTradeRecord;
    failed?: boolean;
    switching?: boolean;
  }>>({});
  const candleRequests = useRef(new Map<number, { bar: CandleInterval; pending: boolean }>());
  const [reflecting, setReflecting] = useState(false);
  const [newMemory, setNewMemory] = useState({ memoryType: 'USER_RULE', instId: '', content: '', pinned: true });
  const [deleteTarget, setDeleteTarget] = useState<TradingAgent | null>(null);

  async function loadAll() {
    setLoading(true);
    try {
      const [list, ws] = await Promise.all([
        quantApi.agents() as Promise<TradingAgent[]>,
        quantApi.agentWsStatus().catch(() => ({})) as Promise<{ state?: string; reason?: string }>,
      ]);
      setAgents(Array.isArray(list) ? list : []);
      setWsStatus(ws ?? {});
      if (Array.isArray(list) && list.length > 0) {
        loadCandlesForAgents(list);
      }
    } catch (error) {
      notify(error instanceof Error ? error.message : t('加载交易 Agent 失败'), { type: 'error' });
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    void loadAll();
  }, []);

  useEffect(() => {
    const createSym = searchParams.get('createSymbol');
    if (createSym && createSym.trim()) {
      const normalized = createSym.trim().toUpperCase();
      setForm({
        ...defaultSingleSymbolForm(),
        name: normalized,
        symbol: normalized,
      });
      setEditorOpen(true);
      const next = new URLSearchParams(searchParams);
      next.delete('createSymbol');
      setSearchParams(next, { replace: true });
    }
  }, [searchParams, setSearchParams]);

  useEffect(() => {
    if (agents.length === 0) return;
    const timer = window.setInterval(async () => {
      try {
        const list = (await quantApi.agents()) as TradingAgent[];
        if (Array.isArray(list)) {
          setAgents(list);
          loadCandlesForAgents(list);
        }
      } catch {
        loadCandlesForAgents(agents);
      }
    }, 10000);
    return () => window.clearInterval(timer);
  }, [agents.length]);

  async function loadRuns(agent: TradingAgent) {
    const request = ++runsRequest.current;
    setSelectedTraceAgent(agent);
    setLoadingRuns(true);
    setRunsError(false);
    try {
      const list = (await quantApi.agentRuns(agent.id, 20)) as AgentRun[];
      if (request !== runsRequest.current) return;
      setRuns(Array.isArray(list) ? list : []);
    } catch (error) {
      if (request !== runsRequest.current) return;
      setRunsError(true);
      notify(error instanceof Error ? error.message : t('加载决策轨迹失败'), { type: 'error' });
    } finally {
      if (request === runsRequest.current) setLoadingRuns(false);
    }
  }

  async function loadMemories(agent: TradingAgent) {
    setSelectedMemoryAgent(agent);
    setLoadingMemories(true);
    try {
      const list = (await quantApi.agentMemories(agent.id)) as AgentMemory[];
      setMemories(Array.isArray(list) ? list : []);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('加载 Agent 记忆失败'), { type: 'error' });
    } finally {
      setLoadingMemories(false);
    }
  }

  async function addMemory(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!selectedMemoryAgent || !newMemory.content.trim()) return;
    setSubmitting(true);
    try {
      await quantApi.addAgentMemory(selectedMemoryAgent.id, {
        memoryType: newMemory.memoryType,
        instId: newMemory.instId.trim() || undefined,
        content: newMemory.content.trim(),
        pinned: newMemory.pinned,
      });
      setNewMemory({ memoryType: 'USER_RULE', instId: '', content: '', pinned: true });
      notify(t('记忆条目已保存'), { type: 'success' });
      await loadMemories(selectedMemoryAgent);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('保存记忆失败'), { type: 'error' });
    } finally {
      setSubmitting(false);
    }
  }

  async function triggerReflect() {
    if (!selectedMemoryAgent || reflecting) return;
    setReflecting(true);
    try {
      const added = (await quantApi.reflectAgent(selectedMemoryAgent.id)) as AgentMemory[];
      notify(`${t('AI 复盘完成，新提炼记忆：')}${Array.isArray(added) ? added.length : 0}`, { type: 'success' });
      await loadMemories(selectedMemoryAgent);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('AI 复盘反思失败'), { type: 'error' });
    } finally {
      setReflecting(false);
    }
  }

  async function togglePinMemory(memoryId: number) {
    if (!selectedMemoryAgent) return;
    try {
      await quantApi.togglePinAgentMemory(selectedMemoryAgent.id, memoryId);
      await loadMemories(selectedMemoryAgent);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('操作失败'), { type: 'error' });
    }
  }

  async function deleteMemory(memoryId: number) {
    if (!selectedMemoryAgent) return;
    try {
      await quantApi.deleteAgentMemory(selectedMemoryAgent.id, memoryId);
      await loadMemories(selectedMemoryAgent);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('删除失败'), { type: 'error' });
    }
  }

  function loadCandlesForAgents(list: TradingAgent[]) {
    for (const agent of list) void loadAgentCandles(agent.id, agent.activePositionSide);
  }

  async function loadAgentCandles(id: number, side?: string | null, selectedBar?: CandleInterval) {
    const previous = candleRequests.current.get(id);
    const bar = selectedBar ?? previous?.bar ?? '1m';
    if (previous?.pending && previous.bar === bar) return;

    const request = { bar, pending: true };
    candleRequests.current.set(id, request);
    if (selectedBar) {
      setCandlesByAgent(prev => ({ ...prev, [id]: { ...prev[id], selectedBar: bar, switching: true, failed: false } }));
    }
    try {
      const [data, trades] = await Promise.all([
        quantApi.agentCandles(id, 60, bar) as Promise<AgentCandlePayload>,
        side ? (quantApi.agentTrades(id, 1) as Promise<AgentTradeRecord[]>).catch(() => []) : [],
      ]);
      if (candleRequests.current.get(id) !== request) return;
      const openTrade = trades.find(trade => trade.status === 'OPEN' && trade.symbol === data.symbol &&
        trade.direction.toUpperCase() === side?.toUpperCase());
      setCandlesByAgent(prev => ({ ...prev, [id]: { selectedBar: bar, data, openTrade } }));
    } catch {
      if (candleRequests.current.get(id) !== request) return;
      setCandlesByAgent(prev => ({ ...prev, [id]: { ...prev[id], selectedBar: bar, switching: false, failed: true } }));
    } finally {
      request.pending = false;
    }
  }

  async function loadTrades(agent: TradingAgent) {
    const request = ++tradesRequest.current;
    setSelectedTradeAgent(agent);
    setLoadingTrades(true);
    setTradesError(false);
    try {
      const data = (await quantApi.agentTrades(agent.id, 100)) as AgentTradeRecord[];
      if (request !== tradesRequest.current) return;
      setTradeRecords(Array.isArray(data) ? data : []);
    } catch (error) {
      if (request !== tradesRequest.current) return;
      setTradesError(true);
      notify(error instanceof Error ? error.message : t('加载开仓记录失败'), { type: 'error' });
    } finally {
      if (request === tradesRequest.current) setLoadingTrades(false);
    }
  }

  async function downloadExitReport() {
    setLoadingExitReport(true);
    try {
      const report = await quantApi.exitCostReport();
      const url = URL.createObjectURL(new Blob([JSON.stringify(report, null, 2)], { type: 'application/json' }));
      const link = document.createElement('a');
      link.href = url;
      link.download = 'fixed-symbol-exit-cost-report.json';
      link.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 1000);
      notify(t('已检查 {scanned} 个 Agent，{filtered} 个的备用止损距离低于成本底线，使用时将自动放宽', {
        scanned: report.scannedAgents, filtered: report.filteredAgents,
      }), { type: 'info' });
    } catch (error) {
      notify(error instanceof Error ? error.message : t('未能生成成本筛选报告'), { type: 'error' });
    } finally {
      setLoadingExitReport(false);
    }
  }

  function openCreate() {
    setForm(defaultSingleSymbolForm());
    setEditorOpen(true);
  }

  function openEdit(agent: TradingAgent) {
    setForm({
      id: agent.id,
      exitPolicyOverrides: agent.exitPolicyOverrides ?? {},
      name: agent.name,
      symbol: agent.activeSymbol || agent.symbolWhitelist || 'BTC-USDT-SWAP',
      runMode: agent.runMode,
      allocatedBudgetUsdt: String(agent.allocatedBudgetUsdt),
      maxLeverage: String(agent.maxLeverage),
      llmProfileId: agent.llmProfileId,
      directionPreference: agent.directionPreference,
    });
    setEditorOpen(true);
  }

  async function submitForm(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (submitting) return;
    setSubmitting(true);
    try {
      await quantApi.saveAgent({
        id: form.id,
        ...(form.runMode === 'AUTO' ? { exitPolicyOverrides: form.exitPolicyOverrides } : {}),
        name: form.name.trim(),
        symbol: form.symbol.trim().toUpperCase(),
        runMode: form.runMode,
        allocatedBudgetUsdt: Number(form.allocatedBudgetUsdt),
        maxOpenPositions: 1,
        maxLeverage: Number(form.maxLeverage),
        llmProfileId: form.llmProfileId,
        directionPreference: form.directionPreference,
        evalIntervalMinutes: 1,
      });
      notify(form.id ? t('交易 Agent 配置已更新') : t('交易 Agent 已创建'), { type: 'success' });
      setEditorOpen(false);
      await loadAll();
    } catch (error) {
      notify(error instanceof Error ? error.message : t('保存交易 Agent 失败'), { type: 'error' });
    } finally {
      setSubmitting(false);
    }
  }

  async function toggleStatus(agent: TradingAgent) {
    setSubmitting(true);
    try {
      if (agent.status === 'RUNNING') {
        await quantApi.pauseAgent(agent.id);
        notify(t('Agent 已暂停'), { type: 'info' });
      } else {
        await quantApi.startAgent(agent.id);
        notify(agent.mode === 'SINGLE_SYMBOL' ? t('Agent 已启动，将按固定合约评估开仓条件') : t('Agent 已启动，将在每轮共享扫盘后自动评估'), { type: 'success' });
      }
      await loadAll();
    } catch (error) {
      notify(error instanceof Error ? error.message : t('切换状态失败'), { type: 'error' });
    } finally {
      setSubmitting(false);
    }
  }

  async function runNow(agent: TradingAgent) {
    setRunningId(agent.id);
    try {
      const run = (await quantApi.runAgentOnce(agent.id)) as AgentRun;
      notify(`${agent.name} · ${run.decision}`, { type: run.decision === 'ERROR' || run.decision === 'BLOCKED' ? 'warning' : 'success' });
      await loadAll();
      await loadRuns(agent);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('试跑失败'), { type: 'error' });
    } finally {
      setRunningId(null);
    }
  }

  async function confirmDelete(agent: TradingAgent) {
    setSubmitting(true);
    try {
      await quantApi.deleteAgent(agent.id);
      setAgents((prev) => prev.filter((item) => item.id !== agent.id));
      setDeleteTarget(null);
      notify(t('交易 Agent 已删除'), { type: 'success' });
      if (selectedTraceAgent?.id === agent.id) {
        setSelectedTraceAgent(null);
        setRuns([]);
      }
      // 后台静默同步列表，不阻塞弹窗关闭也不触发整页闪烁
      void (quantApi.agents() as Promise<TradingAgent[]>)
        .then((list) => { if (Array.isArray(list)) setAgents(list); })
        .catch(() => undefined);
    } catch (error) {
      notify(error instanceof Error ? error.message : t('删除失败'), { type: 'error' });
    } finally {
      setSubmitting(false);
    }
  }

  if (loading) {
    return (
      <PageShell title={t('我的 Agent')}>
        <PanelState loading />
      </PageShell>
    );
  }

  return (
    <PageShell title={t('我的 Agent')}>
      <PageHeader
        title={t('我的交易 Agent')}
        subtitle={t('程序决定方向和开平仓，风控规则限制仓位。AI 异议和复判只记录在决策中心。')}
        onRefresh={() => void loadAll()}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {wsStatus.state ? (
              <span className="inline-flex items-center gap-1.5 rounded-full border border-line-strong bg-raised px-2.5 py-1 text-[11px] text-muted sm:px-3 sm:text-[12px]">
                <span className={cn('size-1.5 rounded-full', wsStatus.state === 'READY' ? 'bg-up' : 'bg-faint')} />
                {t('私有 WS')}: {wsStatus.state}
              </span>
            ) : null}
            <Button variant="quiet" size="sm" disabled={loadingExitReport} onClick={() => void downloadExitReport()}>
              {t(loadingExitReport ? '正在生成报告' : '下载成本筛选报告')}
            </Button>
            <Button variant="primary" size="sm" onClick={openCreate}>
              <Plus size={14} />
              {t('新建 Agent')}
            </Button>
          </div>
        }
      />

      {/* Agent Cards Grid */}
      <AgentCardGrid running={agents.some((agent) => agent.status === 'RUNNING')}>
        {agents.length === 0 ? (
          <div className="col-span-full rounded-[24px] border border-line bg-raised p-10 text-center">
            <div className="mx-auto grid size-12 place-items-center rounded-full bg-accent-soft text-accent-ink">
              <Bot size={22} />
            </div>
            <h2 className="mt-4 font-serif text-[24px] font-medium text-ink">{t('还没有创建个人交易 Agent')}</h2>
            <p className="mx-auto mt-2 max-w-[460px] text-[14px] leading-6 text-muted">
              {t('从内置策略模板一键创建，默认以 PAPER 模拟模式无风险运行，看清每轮决策轨迹后再切入确认下单。')}
            </p>
            <Button className="mt-5" variant="primary" size="md" onClick={openCreate}>
              <Sparkles size={15} />
              {t('创建第一个交易 Agent')}
            </Button>
          </div>
        ) : (
          agents.map((agent) => (
            <div
              key={agent.id}
              className="flex flex-col justify-between rounded-[20px] border border-line bg-raised p-4 shadow-[0_6px_24px_rgba(19,38,27,0.04)] sm:rounded-[24px] sm:p-6"
            >
              <div>
                <div className="flex items-start justify-between gap-3">
                  <div className="min-w-0 flex-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <h3 className="truncate font-serif text-[19px] font-medium leading-6 text-ink sm:text-[22px] sm:leading-7">
                        {agent.name}
                      </h3>
                      <span className="shrink-0 rounded-full bg-sunken px-2 py-0.5 text-[11px] font-medium text-muted">
                        v{agent.versionNo}
                      </span>
                    </div>
                    <div className="mt-2 flex flex-wrap items-center gap-1.5 sm:gap-2">
                      <StatusBadge status={agent.status} />
                      <AgentUptime status={agent.status} startedAt={agent.startedAt} />
                      <span className="rounded-full border border-line-strong px-2.5 py-0.5 text-[11px] font-semibold text-ink">
                        {agent.runMode === 'PAPER'
                          ? t('PAPER · 模拟观察')
                          : agent.runMode === 'MANUAL_CONFIRM'
                            ? t('MANUAL · 手动确认')
                            : t('AUTO · 自动执行')}
                      </span>
                      {agent.activeSymbol ? (
                        <span className="rounded-full bg-[#D6EE8A] px-2.5 py-0.5 text-[11px] font-semibold text-[#13261B]">
                          {agent.activeSymbol}
                        </span>
                      ) : null}
                      {agent.activePositionSide ? (
                        <span className="rounded-full bg-sunken px-2.5 py-0.5 text-[11px] font-semibold text-ink">
                          {t('持仓中')} · {agent.activePositionSide.toUpperCase()}
                          {agent.activeContractSize != null && ` · ${agent.activeContractSize} ${t('张')}`}
                          {agent.activeMarginUsdt != null && ` · ${t('保证金')} ${agent.activeMarginUsdt} USDT`}
                        </span>
                      ) : null}
                    </div>
                  </div>
                </div>

                <div className="mt-4">
                  <AgentKlineChart
                    agentId={agent.id}
                    selectedBar={candlesByAgent[agent.id]?.selectedBar ?? '1m'}
                    onBarChange={(id, bar) => void loadAgentCandles(id, agent.activePositionSide, bar)}
                    switching={candlesByAgent[agent.id]?.switching}
                    failed={candlesByAgent[agent.id]?.failed}
                    payload={candlesByAgent[agent.id]?.data}
                    symbol={agent.activeSymbol || agent.symbolWhitelist || '—'}
                    entryPrice={agent.activePositionSide ? agent.activeEntryPrice : null}
                    trade={agent.activePositionSide?.toUpperCase() === candlesByAgent[agent.id]?.openTrade?.direction.toUpperCase()
                      ? candlesByAgent[agent.id]?.openTrade : undefined}
                  />
                </div>

                <div className="mt-3.5 grid grid-cols-2 gap-x-4 gap-y-3 rounded-[16px] bg-canvas p-3.5 text-[12px] sm:mt-4 sm:grid-cols-5 sm:gap-3 sm:rounded-[18px]">
                  <Metric
                    className="col-span-2 border-b border-line pb-2.5 sm:order-3 sm:col-span-1 sm:border-b-0 sm:pb-0"
                    label={t('累计 / 浮动盈亏')}
                    value={`${Number(agent.cumulativeRealizedPnlUsdt ?? 0) >= 0 ? '+' : ''}${Number(agent.cumulativeRealizedPnlUsdt ?? 0).toFixed(2)} / ${Number(candlesByAgent[agent.id]?.data?.unrealizedPnl ?? 0) >= 0 ? '+' : ''}${Number(candlesByAgent[agent.id]?.data?.unrealizedPnl ?? 0).toFixed(2)}`}
                  />
                  <Metric className="sm:order-1" label={t('固定保证金')} value={`${agent.allocatedBudgetUsdt} USDT`} />
                  <Metric
                    className="sm:order-2"
                    label={t('现有可用保证金')}
                    value={`${(Number(agent.currentEquityUsdt ?? agent.allocatedBudgetUsdt) + Number(candlesByAgent[agent.id]?.data?.unrealizedPnl ?? 0)).toFixed(2)} USDT`}
                  />
                  <Metric className="sm:order-4" label={t('杠杆 / 止盈止损')} value={`${agent.maxLeverage}x · ${agent.mode === 'SINGLE_SYMBOL' && agent.runMode === 'AUTO' ? t('三档止盈') : t('程序规则')}`} />
                  <Metric className="sm:order-5" label={t('手续费')} value={`${Number(agent.cumulativeFeeUsdt ?? 0).toFixed(2)} USDT`} />
                </div>

                {agent.status === 'ERROR_STOPPED' || agent.lastErrorCode === 'SYMBOL_DELISTED_OR_RESTRICTED' ? (
                  <div className="mt-4 rounded-[16px] border border-rose-500/40 bg-down-soft px-3.5 py-2.5 text-[12px] leading-5 text-down">
                    <span className="mr-2 font-semibold">{t('无法交易 · 已自动停止')}</span>
                    {agent.lastSummary || agent.lastErrorCode}
                  </div>
                ) : agent.lastDecision === 'ORDER_ERROR' ? (
                  <div className="mt-4 rounded-[16px] border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-[12px] leading-5 text-amber-200">
                    <span className="mr-2 font-semibold text-amber-400">{t('下单受阻')}</span>
                    {agent.lastSummary || agent.lastErrorCode}
                  </div>
                ) : agent.lastSummary ? (
                  <div className="mt-4 rounded-[16px] border border-line bg-canvas/60 px-3.5 py-2.5 text-[12px] leading-5 text-muted">
                    <span className="mr-2 font-semibold text-ink">{agent.lastDecision || '-'}</span>
                    {agent.lastSummary}
                  </div>
                ) : null}
              </div>

              <div className="mt-4 border-t border-line pt-3.5 sm:mt-5 sm:pt-4">
                {/* Mobile: Clean 2-tier touch layout; Desktop: Single unified row */}
                <div className="flex flex-col gap-2 sm:flex-row sm:flex-wrap sm:items-center">
                  <div className="flex items-center gap-2 sm:contents">
                    <Button
                      variant={agent.status === 'RUNNING' ? 'ghost' : 'primary'}
                      size="sm"
                      className="h-9 flex-1 sm:h-8 sm:flex-none"
                      disabled={submitting}
                      onClick={() => void toggleStatus(agent)}
                    >
                      {agent.status === 'RUNNING' ? <Pause size={13} /> : <Play size={13} />}
                      {agent.status === 'RUNNING' ? t('暂停') : t('启动')}
                    </Button>
                    <Button
                      variant="quiet"
                      size="sm"
                      className="h-9 flex-1 border border-line-strong sm:order-6 sm:h-8 sm:flex-none sm:border-0"
                      onClick={() => openEdit(agent)}
                    >
                      {t('编辑')}
                    </Button>
                    <Button
                      variant="quiet"
                      size="icon"
                      className="size-9 shrink-0 text-muted hover:text-down sm:order-7 sm:ml-auto sm:size-8"
                      aria-label={t('删除')}
                      onClick={() => setDeleteTarget(agent)}
                    >
                      <Trash2 size={14} />
                    </Button>
                  </div>
                  <div className="grid grid-cols-2 gap-2 sm:contents">
                    <Button
                      variant="ghost"
                      size="sm"
                      className="h-9 justify-center sm:order-2 sm:h-8"
                      disabled={runningId === agent.id}
                      onClick={() => void runNow(agent)}
                    >
                      <Zap size={13} />
                      {runningId === agent.id ? t('运行中...') : t('立即试跑')}
                    </Button>
                    <Button variant="ghost" size="sm" className="h-9 justify-center sm:order-3 sm:h-8" onClick={() => void loadRuns(agent)}>
                      <Terminal size={13} />
                      {t('决策轨迹')}
                    </Button>
                    <Button variant="ghost" size="sm" className="h-9 justify-center sm:order-4 sm:h-8" onClick={() => void loadMemories(agent)}>
                      <BookOpen size={13} />
                      {t('记忆与复盘')}
                    </Button>
                    <Button variant="ghost" size="sm" className="h-9 justify-center sm:order-5 sm:h-8" onClick={() => void loadTrades(agent)}>
                      <Sliders size={13} />
                      {t('开仓记录')}
                    </Button>
                  </div>
                </div>
              </div>
            </div>
          ))
        )}
      </AgentCardGrid>

      {/* Agent Memory & Reflection Panel */}
      {selectedMemoryAgent ? (
        <div className="mt-6 rounded-[20px] border border-line bg-raised p-4 sm:mt-8 sm:rounded-[24px] sm:p-6">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <h2 className="font-serif text-[20px] font-medium text-ink sm:text-[22px]">
                {selectedMemoryAgent.name} · {t('长期记忆与复盘反思')}
              </h2>
              <p className="mt-1 text-[13px] text-muted">
                {t('记忆仅供复盘，可手动添加笔记或提炼近期教训。记忆不会更改交易规则。')}
              </p>
            </div>
            <div className="flex flex-wrap gap-2">
              <Button variant="primary" size="sm" disabled={reflecting} onClick={() => void triggerReflect()}>
                <Sparkles size={13} />
                {reflecting ? t('复盘提炼中...') : t('AI 复盘提炼记忆')}
              </Button>
              <Button variant="ghost" size="sm" onClick={() => setSelectedMemoryAgent(null)}>
                {t('收起')}
              </Button>
            </div>
          </div>

          <form className="mt-5 grid gap-3 rounded-[18px] bg-canvas p-4 sm:grid-cols-[140px_140px_minmax(0,1fr)_auto]" onSubmit={(e) => void addMemory(e)}>
            <select
              className="h-10 rounded-[10px] border border-line-strong bg-field px-2.5 text-[13px] text-ink"
              value={newMemory.memoryType}
              onChange={(e) => setNewMemory((c) => ({ ...c, memoryType: e.target.value }))}
            >
              <option value="USER_RULE">{t('用户规则')}</option>
              <option value="LESSON">{t('复盘教训')}</option>
              <option value="SYMBOL_NOTE">{t('币种笔记')}</option>
              <option value="MARKET_REGIME">{t('行情状态')}</option>
            </select>
            <Input
              className="h-10"
              placeholder={t('合约(可选)')}
              value={newMemory.instId}
              onChange={(e) => setNewMemory((c) => ({ ...c, instId: e.target.value }))}
            />
            <Input
              className="h-10"
              required
              placeholder={t('例如：连续长上影线突破时避免追高，优先等待 5M 回踩')}
              value={newMemory.content}
              onChange={(e) => setNewMemory((c) => ({ ...c, content: e.target.value }))}
            />
            <Button variant="primary" size="sm" type="submit" disabled={submitting} className="h-10">
              {t('添加记忆')}
            </Button>
          </form>

          {loadingMemories ? (
            <PanelState loading className="mt-5" />
          ) : memories.length === 0 ? (
            <p className="mt-5 text-[13px] text-muted">{t('暂无记忆条目。可手动添加交易纪律，或在运行几轮后点击「AI 复盘提炼记忆」。')}</p>
          ) : (
            <div className="mt-4 space-y-2.5">
              {memories.map((m) => (
                <div key={m.id} className="flex items-start justify-between gap-3 rounded-[16px] border border-line bg-canvas px-4 py-3">
                  <div className="min-w-0">
                    <div className="flex flex-wrap items-center gap-2 text-[11px] font-semibold">
                      <span className={cn('rounded-full px-2 py-0.5', m.pinned ? 'bg-[#D6EE8A] text-[#13261B]' : 'bg-sunken text-muted')}>
                        {m.memoryType}
                      </span>
                      <span className="rounded-full bg-sunken px-2 py-0.5 text-muted">{t(memorySourceLabels[m.source || 'MANUAL'] ?? m.source ?? '手动')}</span>
                      {m.tradeMode && <span className="rounded-full bg-sunken px-2 py-0.5 text-ink">{m.tradeMode}</span>}
                      {m.instId ? <span className="text-ink">{m.instId}</span> : null}
                      {m.pinned ? <span className="text-accent-ink">{t('置顶')}</span> : null}
                    </div>
                    <p className="mt-1.5 text-[13px] leading-5 text-ink">{m.content}</p>
                  </div>
                  <div className="flex shrink-0 items-center gap-1">
                    <Button variant="quiet" size="icon" aria-label={t('置顶')} onClick={() => void togglePinMemory(m.id)}>
                      <Pin size={13} className={m.pinned ? 'text-accent-ink' : 'text-muted'} />
                    </Button>
                    <Button variant="quiet" size="icon" aria-label={t('删除')} onClick={() => void deleteMemory(m.id)}>
                      <Trash2 size={13} className="text-muted hover:text-down" />
                    </Button>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      ) : null}

      {/* Decision Trace Modal */}
      {selectedTraceAgent ? (
        <div className="fixed inset-0 z-50 flex items-end justify-center bg-[#0B1712]/65 p-0 backdrop-blur-sm sm:items-center sm:p-4">
          <div role="dialog" aria-modal="true" aria-label={t('决策轨迹')} className="flex h-[92dvh] w-full max-w-[880px] flex-col overflow-hidden rounded-t-[22px] border border-line bg-raised shadow-[0_24px_70px_rgba(0,0,0,0.35)] sm:h-auto sm:max-h-[85dvh] sm:rounded-[26px]">
            <div className="flex items-center justify-between gap-3 border-b border-line px-4 py-3 sm:px-6 sm:py-4">
              <div className="min-w-0">
                <h2 className="truncate font-serif text-[18px] font-medium text-ink sm:text-[22px]">
                  {selectedTraceAgent.name} · {t('决策轨迹')}
                </h2>
                <p className="mt-0.5 text-[12px] text-muted">
                  {t('最近 20 次运行的评估结果、下单过程与耗时。')}
                </p>
              </div>
              <Button variant="ghost" size="sm" className="shrink-0" onClick={() => setSelectedTraceAgent(null)}>
                {t('关闭')}
              </Button>
            </div>
            <div className="min-h-0 flex-1 overflow-y-auto p-4 pb-[calc(16px+env(safe-area-inset-bottom))] sm:p-6">
              {loadingRuns ? (
                <PanelState loading />
              ) : runsError ? (
                <p className="text-[13px] text-down">{t('加载决策轨迹失败')}</p>
              ) : runs.length === 0 ? (
                <p className="text-[13px] text-muted">{t('暂无运行记录。点击卡片上的「立即试跑」可马上生成一条完整决策轨迹。')}</p>
              ) : (
                <AgentRunDetails runs={runs} />
              )}
            </div>
          </div>
        </div>
      ) : null}

      {/* Agent Trade Records Modal */}
      {selectedTradeAgent ? (
        <div className="fixed inset-0 z-50 flex items-end justify-center bg-[#0B1712]/65 p-0 backdrop-blur-sm sm:items-center sm:p-4">
          <div role="dialog" aria-modal="true" aria-label={t('开仓记录')} className="flex h-[92dvh] w-full max-w-[920px] flex-col overflow-hidden rounded-t-[22px] border border-line bg-raised shadow-[0_24px_70px_rgba(0,0,0,0.35)] sm:h-auto sm:max-h-[85dvh] sm:rounded-[26px]">
            <div className="flex items-center justify-between gap-3 border-b border-line px-4 py-3 sm:px-6 sm:py-4">
              <div className="min-w-0">
                <h2 className="truncate font-serif text-[18px] font-medium text-ink sm:text-[22px]">
                  {selectedTradeAgent.name} · {t('开仓记录')}
                </h2>
                <p className="mt-0.5 text-[12px] text-muted">
                  {t('总览与明细按该 Agent 最近 100 笔开仓记录统计。')}
                </p>
              </div>
              <Button variant="ghost" size="sm" className="shrink-0" onClick={() => setSelectedTradeAgent(null)}>
                {t('关闭')}
              </Button>
            </div>
            <div className="min-h-0 flex-1 overflow-y-auto p-4 pb-[calc(16px+env(safe-area-inset-bottom))] sm:p-6">
              {loadingTrades ? (
                <PanelState loading />
              ) : tradesError ? (
                <p className="text-[13px] text-down">{t('加载开仓记录失败')}</p>
              ) : tradeRecords.length === 0 ? (
                <p className="text-[13px] text-muted">{t('暂无开仓记录。启动约 1 分钟后开始评估开仓条件。')}</p>
              ) : (
                <AgentTradeDetails trades={tradeRecords}
                  candles={candlesByAgent[selectedTradeAgent.id]?.failed ? undefined : candlesByAgent[selectedTradeAgent.id]?.data}
                  activeTradeId={candlesByAgent[selectedTradeAgent.id]?.openTrade?.id} />
              )}
            </div>
          </div>
        </div>
      ) : null}

      {/* High-Craft Editorial Agent Creation / Edit Studio */}
      {editorOpen ? (
        <div className="fixed inset-0 z-50 flex items-end justify-center bg-[#0B140F]/60 p-0 backdrop-blur-sm sm:items-center sm:p-6">
          <form
            onSubmit={(event) => void submitForm(event)}
            className="flex h-[94dvh] w-full max-w-[1040px] flex-col overflow-hidden rounded-t-[24px] border border-line bg-canvas shadow-[0_32px_90px_rgba(8,18,12,0.34)] sm:h-auto sm:max-h-[92dvh] sm:rounded-[30px]"
          >
            {/* Mobile Sheet Handle */}
            <div className="flex shrink-0 justify-center bg-raised pt-2 sm:hidden">
              <div className="h-1 w-10 rounded-full bg-line-strong" />
            </div>
            {/* Studio Header */}
            <div className="flex shrink-0 items-center justify-between gap-3 border-b border-line bg-raised px-4 py-3 sm:px-8 sm:py-4">
              <div className="flex min-w-0 items-center gap-2.5 sm:gap-3">
                <BrandMark tone="forest" size={26} />
                <div className="min-w-0">
                  <h2 className="truncate font-serif text-[19px] font-normal leading-6 tracking-[-0.02em] text-ink sm:text-[24px] sm:leading-7">
                    {form.id ? t('编辑交易 Agent') : t('打造你的交易 Agent')}
                  </h2>
                  <p className="hidden text-[12px] text-muted sm:block">
                    {t('交易由程序执行，模型仅提供复盘意见。')}
                  </p>
                </div>
              </div>
              <button
                type="button"
                aria-label={t('关闭')}
                className="grid size-9 shrink-0 place-items-center rounded-full border border-line-strong bg-canvas text-muted transition-colors hover:bg-sunken hover:text-ink"
                onClick={() => setEditorOpen(false)}
              >
                <X size={16} />
              </button>
            </div>

            {/* Studio Body: 2-Column Editorial Layout */}
            <div className="grid min-h-0 flex-1 overflow-y-auto lg:grid-cols-[minmax(0,1fr)_330px]">
              {/* Left Scrollable Configuration Canvas */}
              <div className="space-y-4 p-4 sm:space-y-7 sm:p-8">
                {/* 01 Identity, Symbol & Mode */}
                <section className="rounded-[20px] border border-line bg-raised p-4 sm:rounded-[24px] sm:p-6">
                  <div className="mb-3.5 text-[11px] font-semibold uppercase tracking-[0.08em] text-muted sm:mb-4">
                    01 · {t('单币实时身份与运行模式')}
                  </div>

                  <div className="grid gap-3.5 sm:grid-cols-2 sm:gap-4">
                    <Field label={t('Agent 名称')}>
                      <Input
                        required
                        placeholder={t('例如：BTC 实时单币 Agent')}
                        value={form.name}
                        onChange={(event) => setForm((c) => ({ ...c, name: event.target.value }))}
                      />
                    </Field>
                    <Field label={t('交易合约')} hint={t('例如 BTC-USDT-SWAP，实时 WS 订阅')}>
                      <Input
                        required
                        placeholder="BTC-USDT-SWAP"
                        value={form.symbol}
                        onChange={(event) => setForm((c) => ({ ...c, symbol: event.target.value }))}
                      />
                    </Field>
                  </div>

                  <div className="mt-4 grid gap-4 sm:mt-5 sm:grid-cols-2 sm:gap-5">
                    <div>
                      <div className="mb-2 text-[12px] font-medium text-muted">{t('运行模式')}</div>
                      <div className="grid grid-cols-2 gap-2">
                        {([
                          ['AUTO', t('AUTO · 自动'), t('在当前盘按规则开平仓')],
                          ['PAPER', t('PAPER · 演练'), t('本地模拟，不向交易所下单')],
                        ] as const).map(([val, title, desc]) => (
                          <button
                            key={val}
                            type="button"
                            onClick={() => setForm((c) => ({ ...c, runMode: val }))}
                            className={cn(
                              'rounded-[14px] border px-3 py-2 text-left transition-all sm:rounded-[16px] sm:px-3.5 sm:py-2.5',
                              form.runMode === val
                                ? 'border-[#16382B] bg-[#16382B] text-white dark:border-[#D6EE8A] dark:bg-[#D6EE8A] dark:text-[#13261B]'
                                : 'border-line bg-canvas text-ink hover:border-line-strong',
                            )}
                          >
                            <div className="text-[12.5px] font-semibold sm:text-[13px]">{title}</div>
                            <div className={cn('mt-0.5 text-[11px]', form.runMode === val ? 'opacity-80' : 'text-muted')}>{desc}</div>
                          </button>
                        ))}
                      </div>
                    </div>


                    <div>
                      <div className="mb-2 text-[12px] font-medium text-muted">{t('方向偏好')}</div>
                      <div className="grid grid-cols-3 gap-1.5 rounded-full bg-sunken p-1">
                        {([
                          ['BOTH', t('双向')],
                          ['LONG_ONLY', t('仅做多')],
                          ['SHORT_ONLY', t('仅做空')],
                        ] as const).map(([val, label]) => (
                          <button
                            key={val}
                            type="button"
                            onClick={() => setForm((c) => ({ ...c, directionPreference: val }))}
                            className={cn(
                              'h-8 rounded-full text-[12px] font-semibold transition-colors',
                              form.directionPreference === val
                                ? 'bg-raised text-ink shadow-[0_1px_3px_rgba(19,38,27,0.1)]'
                                : 'text-muted hover:text-ink',
                            )}
                          >
                            {label}
                          </button>
                        ))}
                      </div>
                    </div>
                  </div>
                </section>

                {/* 02 Fixed Margin, Leverage & TP/SL */}
                <section className="rounded-[20px] border border-line bg-raised p-4 sm:rounded-[24px] sm:p-6">
                  <div className="mb-3.5 flex flex-wrap items-center justify-between gap-1.5 sm:mb-4">
                    <span className="inline-flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-[0.08em] text-muted">
                      <Sliders size={12} /> 02 · {t('固定保证金与杠杆参数')}
                    </span>
                    <span className="text-[11px] text-faint">{t('盈利不复利 · 亏损递减 · 亏完自动暂停')}</span>
                  </div>
                  <div className="grid grid-cols-1 gap-3.5 sm:grid-cols-2">
                    <Field label={t('固定保证金 (USDT)')} hint={t('每次开仓上限，盈利不复利，亏完自动暂停')}>
                      <Input type="number" min="10" step="5" required value={form.allocatedBudgetUsdt} onChange={(e) => setForm((c) => ({ ...c, allocatedBudgetUsdt: e.target.value }))} />
                    </Field>
                    <Field label={t('杠杆倍数 (1–100x)')} hint={t('按保证金 × 杠杆计算名义仓位')}>
                      <Input type="number" min="1" max="100" required value={form.maxLeverage} onChange={(e) => setForm((c) => ({ ...c, maxLeverage: e.target.value }))} />
                    </Field>
                  </div>
                </section>
                {form.runMode === 'AUTO' && (
                  <ExitPolicyEditor symbol={form.symbol} overrides={form.exitPolicyOverrides}
                    onChange={(exitPolicyOverrides) => setForm((current) => ({ ...current, exitPolicyOverrides }))} />
                )}
              </div>

              {/* Right Sticky Atmospheric Preview Card */}
              <div className="relative flex flex-col justify-between overflow-hidden border-t border-line bg-[#143528] p-5 text-white sm:p-6 lg:border-l lg:border-t-0">
                <div
                  className="pointer-events-none absolute inset-0"
                  style={{
                    background:
                      'radial-gradient(80% 70% at 80% 15%, rgba(92, 148, 114, 0.45) 0%, rgba(20, 53, 40, 0.92) 58%, rgba(10, 26, 19, 0.99) 100%)',
                  }}
                />
                <div className="grain-overlay pointer-events-none absolute inset-0 opacity-35 mix-blend-overlay" />

                <div className="relative z-10">
                  <div className="flex items-center justify-between">
                    <span className="inline-flex items-center gap-1.5 rounded-full bg-[#D6EE8A] px-2.5 py-0.5 text-[11px] font-semibold text-[#13261B]">
                      <ShieldCheck size={12} />
                      {form.runMode}
                    </span>
                    <span className="text-[11px] text-white/60">{t('实时单币连续模式')}</span>
                  </div>

                  <h3 className="mt-4 font-serif text-[22px] font-normal leading-7 text-white sm:text-[26px] sm:leading-8">
                    {form.name.trim() || t('未命名 Agent')}
                  </h3>
                  <p className="mt-1 text-[12px] text-white/65">
                    {t('绑定合约')} · {(form.symbol.trim() || 'BTC-USDT-SWAP').toUpperCase()}
                  </p>

                  <div className="mt-5 space-y-2.5 rounded-[20px] border border-white/12 bg-white/[0.07] p-4 text-[12px] backdrop-blur-sm sm:mt-6 sm:space-y-3">
                    <div className="flex justify-between gap-2">
                      <span className="text-white/60">{t('固定保证金')}</span>
                      <span className="font-semibold text-white">{form.allocatedBudgetUsdt || 0} USDT</span>
                    </div>
                    <div className="flex justify-between gap-2">
                      <span className="text-white/60">{t('杠杆 / 名义仓位')}</span>
                      <span className="font-semibold text-white">
                        {form.maxLeverage}x · ~{(Number(form.allocatedBudgetUsdt || 0) * Number(form.maxLeverage || 1)).toFixed(0)} USDT
                      </span>
                    </div>
                    <div className="flex justify-between gap-2">
                      <span className="text-white/60">{t('止盈 / 止损')}</span>
                      <span className="text-right font-semibold text-[#D6EE8A]">{form.runMode === 'AUTO' ? t('三档止盈和分段止损') : t('程序规则')}</span>
                    </div>
                    <div className="flex justify-between gap-2">
                      <span className="text-white/60">{t('开仓节奏')}</span>
                      <span className="text-right font-semibold text-[#D6EE8A]">{t('启动约 1 分钟后评估 · 平仓后重新评估')}</span>
                    </div>
                  </div>
                </div>

                {/* Desktop Submit / Cancel Buttons */}
                <div className="relative z-10 mt-6 hidden space-y-2.5 lg:block">
                  <button
                    type="submit"
                    disabled={submitting}
                    className="h-11 w-full rounded-full bg-[#D6EE8A] text-[14px] font-semibold text-[#13261B] shadow-[0_6px_20px_rgba(0,0,0,0.22)] transition-all hover:brightness-105 disabled:opacity-50"
                  >
                    {submitting ? t('提交中') : form.id ? t('保存新版本') : t('创建交易 Agent')}
                  </button>
                  <button
                    type="button"
                    onClick={() => setEditorOpen(false)}
                    className="h-10 w-full rounded-full border border-white/15 bg-white/5 text-[13px] font-medium text-white/80 transition-colors hover:bg-white/12"
                  >
                    {t('取消')}
                  </button>
                </div>
              </div>
            </div>

            {/* Mobile Sticky Footer Action Bar (always visible without scrolling) */}
            <div className="flex shrink-0 items-center gap-2.5 border-t border-line bg-raised px-4 py-3 pb-[calc(12px+env(safe-area-inset-bottom))] lg:hidden">
              <button
                type="button"
                onClick={() => setEditorOpen(false)}
                className="h-11 flex-1 rounded-full border border-line-strong bg-canvas text-[14px] font-medium text-ink transition-colors hover:bg-sunken"
              >
                {t('取消')}
              </button>
              <button
                type="submit"
                disabled={submitting}
                className="h-11 flex-[2] rounded-full bg-[#16382B] text-[14px] font-semibold text-[#D6EE8A] shadow-[0_4px_14px_rgba(19,38,27,0.2)] transition-all hover:brightness-110 disabled:opacity-50 dark:bg-[#D6EE8A] dark:text-[#13261B]"
              >
                {submitting ? t('提交中') : form.id ? t('保存新版本') : t('创建交易 Agent')}
              </button>
            </div>
          </form>
        </div>
      ) : null}

      <ConfirmDialog
        open={Boolean(deleteTarget)}
        title={t('删除交易 Agent')}
        content={deleteTarget ? `${t('确认删除 Agent「')}${deleteTarget.name}${t('」？历史订单不受影响，但该 Agent 配置将被移除。')}` : ''}
        confirmLabel={t('删除')}
        pendingLabel={t('删除中...')}
        cancelLabel={t('返回')}
        tone="warning"
        pending={submitting}
        onConfirm={() => { if (deleteTarget) void confirmDelete(deleteTarget); }}
        onClose={() => setDeleteTarget(null)}
      />
    </PageShell>
  );
}

function Metric({ label, value, className }: { label: string; value: string; className?: string }) {
  return (
    <div className={cn('min-w-0', className)}>
      <div className="text-[11px] leading-4 text-muted">{label}</div>
      <div className="mt-0.5 truncate font-semibold tabular-nums leading-5 text-ink">{value}</div>
    </div>
  );
}

const RuntimeClock = createContext(0);

function AgentCardGrid({ running, children }: { running: boolean; children: ReactNode }) {
  const [now, setNow] = useState(Date.now);
  useEffect(() => {
    if (!running) return;
    setNow(Date.now());
    const timer = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(timer);
  }, [running]);

  return (
    <RuntimeClock.Provider value={now}>
      <div className="mt-6 grid gap-5 lg:grid-cols-2">{children}</div>
    </RuntimeClock.Provider>
  );
}

function AgentUptime({ status, startedAt }: Pick<TradingAgent, 'status' | 'startedAt'>) {
  const now = useContext(RuntimeClock);
  const start = startedAt ? Date.parse(startedAt) : NaN;
  let value = status === 'PAUSED' ? t('已暂停') : '—';
  if (status === 'RUNNING' && now >= start) {
    const elapsed = Math.floor((now - start) / 1000);
    const days = Math.floor(elapsed / 86400);
    const hours = Math.floor(elapsed / 3600) % 24;
    const minutes = Math.floor(elapsed / 60) % 60;
    const seconds = String(elapsed % 60).padStart(2, '0');
    if (days) value = t('{days}天 {hours}小时 {minutes}分', { days, hours, minutes });
    else if (hours) value = t('{hours}小时 {minutes}分', { hours, minutes });
    else value = t('{minutes}分 {seconds}秒', { minutes, seconds });
  }

  return (
    <span className="inline-flex items-center gap-1 rounded-full bg-canvas px-2.5 py-0.5 text-[11px] text-muted">
      <Clock size={12} aria-hidden /> {t('运行时间')} <b className="font-medium tabular-nums text-ink">{value}</b>
    </span>
  );
}

function StatusBadge({ status }: { status: TradingAgent['status'] }) {
  if (status === 'RUNNING') {
    return (
      <span className="inline-flex items-center gap-1.5 rounded-full bg-[#D6EE8A] px-2.5 py-0.5 text-[11px] font-semibold text-[#13261B]">
        <span className="size-1.5 rounded-full bg-[#13261B]" />
        {t('运行中')}
      </span>
    );
  }
  if (status === 'ERROR_STOPPED') {
    return (
      <span className="inline-flex items-center rounded-full bg-down-soft px-2.5 py-0.5 text-[11px] font-semibold text-down">
        {t('异常停止')}
      </span>
    );
  }
  return (
    <span className="inline-flex items-center rounded-full bg-sunken px-2.5 py-0.5 text-[11px] font-medium text-muted">
      {t('已暂停')}
    </span>
  );
}
