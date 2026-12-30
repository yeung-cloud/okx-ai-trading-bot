import { useEffect, useState } from 'react';
import { useNotify } from 'react-admin';
import { quantApi } from '../api/quantApi';
import { PageHeader, PageShell } from '../components/PageShell';
import { PanelState } from '../components/PanelState';
import { Alert } from '../components/ui/alert';
import { cn } from '../lib/cn';
import { t, useLanguage } from '../i18n';

type AgentTradeItem = {
  id: number;
  agentId: number;
  agentName: string;
  symbol: string;
  direction: string;
  orderId?: string | null;
  marginUsdt: number;
  leverage: number;
  contractSize: number;
  entryPrice: number;
  tpPrice?: number | null;
  slPrice?: number | null;
  exitPrice?: number | null;
  realizedPnlUsdt?: number | null;
  feeUsdt?: number | null;
  status: string;
  aiModel?: string | null;
  analysisReason?: string | null;
  openedAt: string;
  closedAt?: string | null;
};

export function AutoTradeRecordList() {
  useLanguage();
  const notify = useNotify();
  const [items, setItems] = useState<AgentTradeItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  async function load() {
    setLoading(true);
    setError('');
    try {
      const data = (await quantApi.allAgentTrades({ limit: 100 })) as AgentTradeItem[];
      setItems(Array.isArray(data) ? data : []);
    } catch (err) {
      const msg = err instanceof Error ? err.message : t('加载交易复盘失败');
      setError(msg);
      notify(msg, { type: 'error' });
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    void load();
  }, []);

  return (
    <PageShell title={t('交易复盘')}>
      <PageHeader
        title={t('交易复盘')}
        subtitle={`${t('展示所有单币实时 Agent 的开平仓记录与 AI 决策依据')} · ${t('共 ')}${items.length}${t(' 条')}`}
        onRefresh={() => void load()}
        refreshing={loading}
      />

      <div className="mt-5 space-y-3.5">
        {error ? <Alert severity="error">{error}</Alert> : null}
        {loading && items.length === 0 ? (
          <PanelState loading />
        ) : items.length === 0 ? (
          <PanelState>{t('暂无 Agent 开单记录。启动单币 Agent 后将自动记录每笔交易复盘。')}</PanelState>
        ) : (
          items.map((item) => (
            <div key={item.id} className="rounded-[20px] border border-line bg-raised p-5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="rounded-md bg-accent-soft px-2.5 py-0.5 text-[12px] font-semibold text-accent-ink">
                    {item.agentName}
                  </span>
                  <span className="font-mono text-[15px] font-semibold text-ink">{item.symbol}</span>
                  <span
                    className={cn(
                      'rounded-md px-2 py-0.5 text-[11px] font-semibold',
                      item.direction === 'LONG' ? 'bg-up-soft text-up' : 'bg-down-soft text-down',
                    )}
                  >
                    {item.direction}
                  </span>
                  <span
                    className={cn(
                      'rounded-md px-2 py-0.5 text-[11px] font-semibold',
                      item.status === 'OPEN' ? 'bg-up-soft text-up' : 'bg-sunken text-muted',
                    )}
                  >
                    {item.status === 'OPEN' ? t('持仓中') : t('已平仓')}
                  </span>
                  {item.aiModel ? <span className="text-[12px] text-muted">{item.aiModel}</span> : null}
                </div>
                <span className="text-[12px] text-faint">
                  {new Date(item.openedAt).toLocaleString()}
                  {item.closedAt ? ` → ${new Date(item.closedAt).toLocaleString()}` : ''}
                </span>
              </div>

              <div className="mt-3.5 grid grid-cols-2 gap-3 rounded-[14px] bg-canvas p-3.5 text-[12px] sm:grid-cols-7">
                <div>
                  <div className="text-[11px] text-muted">{t('保证金 / 杠杆')}</div>
                  <div className="mt-0.5 font-semibold text-ink">{item.marginUsdt} U · {item.leverage}x</div>
                </div>
                <div>
                  <div className="text-[11px] text-muted">{t('张数 / 入场价')}</div>
                  <div className="mt-0.5 font-semibold text-ink">{item.contractSize} @ {item.entryPrice}</div>
                </div>
                <div>
                  <div className="text-[11px] text-muted">{t('移动止盈价')}</div>
                  <div className="mt-0.5 font-semibold text-up">{item.tpPrice ?? '-'}</div>
                </div>
                <div>
                  <div className="text-[11px] text-muted">{t('移动止损价')}</div>
                  <div className="mt-0.5 font-semibold text-down">{item.slPrice ?? '-'}</div>
                </div>
                <div>
                  <div className="text-[11px] text-muted">{t('平仓价')}</div>
                  <div className="mt-0.5 font-semibold text-ink">{item.exitPrice ?? '-'}</div>
                </div>
                <div>
                  <div className="text-[11px] text-muted">{t('手续费')}</div>
                  <div className="mt-0.5 font-semibold text-ink">{Number(item.feeUsdt ?? 0).toFixed(2)} U</div>
                </div>
                <div>
                  <div className="text-[11px] text-muted">{t('已实现盈亏')}</div>
                  <div
                    className={cn(
                      'mt-0.5 font-semibold',
                      item.realizedPnlUsdt == null
                        ? 'text-muted'
                        : Number(item.realizedPnlUsdt) >= 0
                          ? 'text-up'
                          : 'text-down',
                    )}
                  >
                    {item.realizedPnlUsdt == null
                      ? '-'
                      : `${Number(item.realizedPnlUsdt) >= 0 ? '+' : ''}${Number(item.realizedPnlUsdt).toFixed(2)} USDT`}
                  </div>
                </div>
              </div>

              {item.analysisReason ? (
                <p className="mt-3 text-[13px] leading-5 text-muted">
                  <span className="mr-1.5 font-semibold text-ink">{t('AI 分析依据')}:</span>
                  {item.analysisReason}
                </p>
              ) : null}
            </div>
          ))
        )}
      </div>
    </PageShell>
  );
}
