import { t } from '../i18n';
import { DetailMetric, directionLabel } from './AgentDetailMetrics';

type AgentRunStep = {
  stepNo: number;
  stage: string;
  status: string;
  detail: string;
  elapsedMs: number;
};

export type AgentRun = {
  id: number;
  agentId: number;
  agentVersionNo: number;
  scanRunId?: string | null;
  runMode: string;
  decision: string;
  selectedInstId?: string | null;
  selectedDirection?: string | null;
  llmModel?: string | null;
  summaryReason?: string | null;
  steps: AgentRunStep[];
  elapsedMs: number;
  createdAt: string;
};

type Outcome = 'opened' | 'skipped' | 'orderError';
type Decision = { label: string; outcome?: Outcome };
const decisions: Record<string, Decision> = {
  OPENED: { label: '已开仓', outcome: 'opened' },
  EXECUTED: { label: '已开仓', outcome: 'opened' },
  OPEN_LONG: { label: '已开仓 · 看涨做多', outcome: 'opened' },
  OPEN_SHORT: { label: '已开仓 · 看跌做空', outcome: 'opened' },
  AUTO_ORDER_EXECUTED: { label: '已自动开仓', outcome: 'opened' },
  PAPER_TRADE: { label: '已模拟开仓', outcome: 'opened' },
  MANUAL_ORDER_CREATED: { label: '已创建订单，等待人工确认' },
  CLOSED: { label: '已平仓' },
  ENTRY_PENDING: { label: '等待交易所确认开仓' },
  ORDER_ERROR: { label: '下单异常', outcome: 'orderError' },
  PAUSED_EXTERNAL_CLOSE: { label: '检测到手动/外部平仓已暂停' },
  PAUSED_BUDGET_EXHAUSTED: { label: '保证金已用尽，已暂停' },
  PAUSED_BELOW_MIN_SIZE: { label: '低于最小下单量，已暂停' },
  SYMBOL_UNAVAILABLE: { label: '合约不可交易，已停止' },
  ERROR: { label: '运行异常' },
  BLOCKED: { label: '本轮评估被拦截', outcome: 'skipped' },
  WAIT: { label: '观望', outcome: 'skipped' },
  SKIP: { label: '跳过/观望', outcome: 'skipped' },
  MAKER_TIMEOUT_CANCELLED: { label: '挂单超时，已撤单', outcome: 'skipped' },
};
const skipLabels: Record<string, string> = {
  SKIP_AI_WAIT: 'AI 观望', SKIP_AI_NEUTRAL: 'AI 观望',
  SKIP_OVEREXTENDED: '偏离过大防追高', SKIP_ENTRY_RISK: '仓位/风控拦截',
  SKIP_DIRECTION_CONFLICT: '方向判断冲突', SKIP_EXIT_PLAN: '止盈止损计划未通过',
  SKIP_RISK_MIN_SIZE: '风控调整后仓位过小', SKIP_CHOP_REGIME: '行情震荡，暂不入场',
  SKIP_COUNTER_TREND: '方向与趋势相反', SKIP_COUNTER_4H: '方向与四小时趋势相反',
  SKIP_WEAK_GAP: '多空信号差距过小', SKIP_MACRO_WINDOW: '重大事件期间暂停入场',
  SKIP_NEWS_VETO: '消息风险过高', SKIP_MID_RANGE: '价格处于区间中段',
  SKIP_NO_SETUP: '暂无入场机会', SKIP_FLOW_DIVERGENCE: '资金流与方向不一致',
  SKIP_BTC_ANCHOR: '比特币走势不支持入场', SKIP_LOW_CONFLUENCE: '支持入场的信号不足',
};
const stageLabels: Record<string, string> = {
  AI_ANALYSIS: 'AI 看盘分析', SIZING: '仓位与风控核对', ORDER: '交易所下单执行',
  PROTECTION: '止盈止损保护单', REVERSAL_REVIEW: '持仓反转复审', FILTER: '筛选候选合约',
  RULE_DECISION: '程序方向判断', LLM_DECISION: 'AI 看盘分析', TOOL_CALL: '查询辅助数据', RISK_GATE: '仓位与风控核对',
  EXECUTION: '执行交易决策', SYMBOL_CHECK: '合约可交易性检查',
};
const stepLabels: Record<string, string> = {
  PASSED: '通过', SKIPPED: '跳过/观望', FAILED: '未通过', BLOCKED: '已拦截', ERROR: '运行异常',
};
const modeLabels: Record<string, string> = { PAPER: '模拟交易', MANUAL_CONFIRM: '人工确认', AUTO: '自动交易' };

function decisionInfo(code: string): Decision {
  if (code.startsWith('SKIP_') || code.startsWith('SKIPPED_')) return { label: skipLabels[code] ?? '跳过/观望', outcome: 'skipped' };
  return decisions[code] ?? { label: code };
}

// Expand the compact key/value fields written by the two trading engines. Keep IDs and model names intact.
const detailFields: Record<string, string> = {
  margin: '投入保证金', budget: '保证金预算', lever: '杠杆', sz: '合约张数', filled: '成交张数',
  entry: '开仓价', avgPx: '成交均价', ordId: '订单编号', SL: '止损价', TP: '止盈价',
};
function readableTrace(text: string) {
  return text
    .replace(/(?<![\w-])(margin|budget|lever|sz|filled|entry|avgPx|ordId|SL|TP)=(?=\S)/g,
      (_, key: string) => t(detailFields[key]) + ' ')
    .replace(/(?<![\w-])(LONG|SHORT)(?![\w-])/g, side => directionLabel(side))
    .replace(/(?<![\w-])(TP|SL)(?=\s)/g, key => t(detailFields[key]))
    .replace(/PAPER 模拟/g, t('模拟交易'));
}

function runDuration(run: AgentRun) {
  // The realtime engine persists a placeholder zero for total time, including runs with timed steps.
  return Number.isFinite(run.elapsedMs) && run.elapsedMs >= 0 && !(run.elapsedMs === 0 && run.scanRunId?.startsWith('rt-'))
    ? run.elapsedMs : null;
}

export function AgentRunDetails({ runs }: { runs: AgentRun[] }) {
  const counts = { opened: 0, skipped: 0, orderError: 0 };
  const times: number[] = [];
  for (const run of runs) {
    const { outcome } = decisionInfo(run.decision);
    if (outcome) counts[outcome]++;
    const elapsed = runDuration(run);
    if (elapsed != null) times.push(elapsed);
  }
  const average = times.length ? Math.round(times.reduce((sum, ms) => sum + ms, 0) / times.length) : null;

  return <div className="space-y-3.5">
    <dl className="grid grid-cols-2 gap-px overflow-hidden rounded-xl border border-line bg-line sm:grid-cols-5">
      <DetailMetric label={t('总评估次数')} value={runs.length} />
      <DetailMetric label={t('成功开仓')} value={counts.opened} />
      <DetailMetric label={t('观望/跳过')} value={counts.skipped} />
      <DetailMetric label={t('下单异常')} value={counts.orderError} />
      <DetailMetric label={t('平均耗时')} value={average == null ? '—' : t('{n} 毫秒', { n: average })}
        note={times.length < runs.length ? t('{n} 次记录了总耗时', { n: times.length }) : undefined} />
    </dl>
    {runs.map(run => {
      const { label, outcome } = decisionInfo(run.decision);
      const strong = run.decision === 'OPEN_SHORT' || run.decision === 'AUTO_ORDER_EXECUTED' || run.decision === 'MANUAL_ORDER_CREATED';
      const badge = strong ? 'bg-[#16382B] text-[#F7FAF4]' : outcome === 'opened' ? 'bg-[#D6EE8A] text-[#13261B]'
        : outcome === 'skipped' || run.decision === 'CLOSED' ? 'bg-sunken text-muted' : 'bg-down-soft text-down';
      const elapsed = runDuration(run);
      return <article key={run.id} className="rounded-[18px] border border-line bg-canvas p-4">
        <header className="flex flex-wrap items-center justify-between gap-2">
          <div className="flex flex-wrap items-center gap-2">
            <span className={`inline-flex rounded-full px-2.5 py-0.5 text-[11px] font-semibold ${badge}`}>{t(label)}</span>
            <strong className="text-[13px] text-ink">{run.selectedInstId} {run.selectedDirection && directionLabel(run.selectedDirection)}</strong>
            <span className="text-xs text-muted">
              v{run.agentVersionNo} · {t(modeLabels[run.runMode] ?? run.runMode)} · {run.llmModel && run.llmModel !== 'REALTIME_SINGLE_SYMBOL' ? run.llmModel : t('实时引擎')}
              {elapsed != null && <> · {t('{n} 毫秒', { n: elapsed })}</>}
            </span>
          </div>
          <time className="text-xs text-faint" dateTime={run.createdAt}>{new Date(run.createdAt).toLocaleString()}</time>
        </header>
        {run.summaryReason && <p className="mt-2 wrap-anywhere text-[13px] leading-5 text-ink/90">{readableTrace(run.summaryReason)}</p>}
        {Boolean(run.steps?.length) && <ol className="mt-3 grid gap-2 sm:grid-cols-3">
          {run.steps.map(step => <li key={step.stepNo} className="min-w-0 rounded-[14px] border border-line bg-raised p-3">
            <div className="flex flex-wrap items-center justify-between gap-1 text-[11px] font-semibold">
              <span className="text-ink">{step.stepNo}. {t(stageLabels[step.stage] ?? step.stage)}</span>
              <span className={step.status === 'PASSED' ? 'text-up' : step.status === 'SKIPPED' ? 'text-muted' : 'text-down'}>
                {t(stepLabels[step.status] ?? step.status)}{Number.isFinite(step.elapsedMs) && <> · {t('{n} 毫秒', { n: step.elapsedMs })}</>}
              </span>
            </div>
            <p className="mt-1.5 wrap-anywhere text-xs leading-5 text-muted">{step.detail && readableTrace(step.detail)}</p>
          </li>)}
        </ol>}
      </article>;
    })}
  </div>;
}
