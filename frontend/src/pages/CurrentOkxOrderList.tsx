import { useEffect, useState } from 'react';
import { useNotify } from 'react-admin';
import { quantApi } from '../api/quantApi';
import { PageHeader, PageShell } from '../components/PageShell';
import { PanelState } from '../components/PanelState';
import { StatusChip } from '../components/StatusChip';
import { Alert } from '../components/ui/alert';
import { formatPrice, formatSide } from '../formatters';
import { cn } from '../lib/cn';
import { getLanguage, t, useLanguage } from '../i18n';

type OrderRow = Record<string, unknown>;

export function CurrentOkxOrderList() {
  useLanguage();
  const notify = useNotify();
  const [normalOrders, setNormalOrders] = useState<OrderRow[]>([]);
  const [algoOrders, setAlgoOrders] = useState<OrderRow[]>([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [availabilityMessage, setAvailabilityMessage] = useState('');

  async function load(silent = false) {
    silent ? setRefreshing(true) : setLoading(true);
    try {
      const binding = (await quantApi.accountBindingStatus()) as { bound?: boolean };
      if (!binding.bound) {
        setNormalOrders([]);
        setAlgoOrders([]);
        setAvailabilityMessage(t('当前账号未绑定 OKX API，无法查询交易所活动委托。'));
        return;
      }
      const [normal, algo] = await Promise.all([
        quantApi.currentOkxOrders(),
        quantApi.currentOkxAlgoOrders(),
      ]);
      setNormalOrders(Array.isArray(normal) ? (normal as OrderRow[]) : []);
      setAlgoOrders(Array.isArray(algo) ? (algo as OrderRow[]) : []);
      setAvailabilityMessage('');
    } catch (error) {
      setAvailabilityMessage(t('OKX 活动委托查询失败；已显示的数据可能过期，请检查接口状态后重试。'));
      notify(error instanceof Error ? error.message : t('OKX委托加载失败'), { type: 'error' });
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }

  useEffect(() => {
    void load();
    const timer = window.setInterval(() => void load(true), 10000);
    return () => window.clearInterval(timer);
  }, []);

  return (
    <PageShell title={t('当前委托/保护单')}>
      <PageHeader
        title={t('当前委托/保护单')}
        subtitle={t('移动止盈止损保护单 {protective} 个 · 普通委托 {standard} 条', {
          protective: algoOrders.length,
          standard: normalOrders.length,
        })}
        onRefresh={() => void load(true)}
        refreshing={refreshing}
      />

      <div className="mt-5 space-y-6">
        {availabilityMessage ? <Alert severity="warning">{availabilityMessage}</Alert> : null}

        {loading ? (
          <PanelState loading />
        ) : algoOrders.length === 0 && normalOrders.length === 0 ? (
          <PanelState>{t('当前没有活跃的止盈止损保护单或普通委托。')}</PanelState>
        ) : (
          <>
            {algoOrders.length > 0 ? (
              <section>
                <div className="mb-3 flex items-center justify-between">
                  <h2 className="text-[13px] font-semibold uppercase tracking-[0.06em] text-muted">
                    {t('各合约移动止盈 / 止损保护单')} ({algoOrders.length})
                  </h2>
                  <span className="text-[12px] text-faint">{t('每 10 秒自动同步 OKX 交易所实时保护单')}</span>
                </div>
                <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
                  {algoOrders.map((row, index) => {
                    const id = String(row.algoId ?? row.algoClOrdId ?? index);
                    const instId = String(row.instId ?? '-');
                    const posSide = String(row.posSide ?? '').toLowerCase();
                    const isLong = posSide === 'long' || (posSide !== 'short' && String(row.side ?? '').toLowerCase() === 'sell');
                    const tp = row.tpTriggerPrice != null && Number(row.tpTriggerPrice) > 0
                      ? Number(row.tpTriggerPrice)
                      : String(row.role ?? '').includes('TAKE_PROFIT') && Number(row.triggerPrice) > 0
                        ? Number(row.triggerPrice)
                        : null;
                    const sl = row.slTriggerPrice != null && Number(row.slTriggerPrice) > 0
                      ? Number(row.slTriggerPrice)
                      : String(row.role ?? '').includes('STOP_LOSS') && Number(row.triggerPrice) > 0
                        ? Number(row.triggerPrice)
                        : null;

                    return (
                      <div
                        key={id}
                        className="flex flex-col justify-between rounded-[22px] border border-line bg-raised p-5 shadow-[0_6px_22px_rgba(19,38,27,0.04)]"
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div>
                            <div className="flex items-center gap-2">
                              <span className="font-mono text-[17px] font-semibold text-ink">{instId}</span>
                              <span
                                className={cn(
                                  'rounded-full px-2 py-0.5 text-[11px] font-semibold',
                                  isLong ? 'bg-emerald-500/15 text-up' : 'bg-rose-500/15 text-down',
                                )}
                              >
                                {posSide ? posSide.toUpperCase() : formatSide(row.side)}
                              </span>
                            </div>
                            <div className="mt-1 text-[11px] text-muted">
                              {t('数量')} {String(row.size ?? '-')} · {String(row.ordType ?? 'oco').toUpperCase()} · #{id.slice(-8)}
                            </div>
                          </div>
                          <div className="text-right"><StatusChip value={String(row.status ?? 'live')} /><ExitOrderLabel row={row} /></div>
                        </div>

                        <div className="mt-4 grid grid-cols-2 gap-3">
                          <div className="rounded-[16px] border border-emerald-500/25 bg-emerald-500/[0.06] p-3">
                            <div className="text-[11px] font-medium text-muted">{t('移动止盈价 (TP)')}</div>
                            <div className="mt-1 font-mono text-[16px] font-semibold text-up">
                              {tp != null ? formatPrice(tp) : '—'}
                            </div>
                          </div>
                          <div className="rounded-[16px] border border-rose-500/25 bg-rose-500/[0.06] p-3">
                            <div className="text-[11px] font-medium text-muted">{t('移动止损价 (SL)')}</div>
                            <div className="mt-1 font-mono text-[16px] font-semibold text-down">
                              {sl != null ? formatPrice(sl) : '—'}
                            </div>
                          </div>
                        </div>

                        <div className="mt-3 flex items-center justify-between text-[11px] text-faint">
                          <span>{t('随浮盈自动逐级移动止盈/止损')}</span>
                          <span>{formatTime(row.updatedAt ?? row.createdAt)}</span>
                        </div>
                      </div>
                    );
                  })}
                </div>
              </section>
            ) : null}

            {normalOrders.length > 0 ? (
              <section>
                <h2 className="mb-3 text-[13px] font-semibold uppercase tracking-[0.06em] text-muted">
                  {t('普通活动委托')} ({normalOrders.length})
                </h2>
                <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
                  {normalOrders.map((row, index) => (
                    <div key={String(row.ordId ?? index)} className="rounded-[18px] border border-line bg-raised p-4 text-[12px]">
                      <div className="flex items-center justify-between">
                        <span className="font-semibold text-ink">{String(row.instId ?? '-')}</span>
                        <div className="text-right"><StatusChip value={String(row.status ?? '')} /><ExitOrderLabel row={row} /></div>
                      </div>
                      <div className="mt-2 flex justify-between text-muted">
                        <span>{formatSide(row.side)} / {formatSide(row.posSide)}</span>
                        <span>{t('价格')} {formatPrice(row.price)} · {t('数量')} {String(row.size ?? '-')}</span>
                      </div>
                    </div>
                  ))}
                </div>
              </section>
            ) : null}
          </>
        )}
      </div>
    </PageShell>
  );
}

function ExitOrderLabel({ row }: { row: OrderRow }) {
  if (!row.exitLevel) return null;
  return <div className="mt-1 text-xs text-muted">{String(row.exitLevel)} · {t('交易')} #{String(row.strategyTradeId)}</div>;
}

function formatTime(value: unknown) {
  if (!value) return '-';
  const date = new Date(String(value));
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString(getLanguage());
}
