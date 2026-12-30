import { useEffect, useState } from 'react';
import { getAuthToken, getAuthUser } from '../api/auth';
import { otherToken, switchTerminal, terminalStatus, type Terminal } from '../api/terminal';
import { t, useLanguage } from '../i18n';
import { cn } from '../lib/cn';
import { LoaderCircle } from 'lucide-react';

function alertLabel(code: string) {
  switch (code) {
    case 'EMERGENCY_STOP': return t('紧急停止');
    case 'PROTECTION_ATTENTION': return t('保护异常');
    case 'PROTECTION_UNVERIFIED': return t('保护待核实');
    case 'PROTECTION_STALE': return t('保护核验过期');
    case 'PROTECTION_UNKNOWN': return t('保护状态未知');
    case 'UNKNOWN_ORDER': return t('订单待核对');
    case 'UNMANAGED': return t('未接管持仓');
    case 'AGENT_ERROR': return t('Agent 异常');
    default: return t('状态未知');
  }
}

function currentWarnings(current: Terminal | undefined, offline: boolean) {
  if (offline) return [t('状态未知')];
  if (!current || current.mode === 'DISABLED') return [];
  const warnings = current.alerts.map(alertLabel);
  if (!current.bound) warnings.push(t('未绑定'));
  if (!warnings.length && current.engine !== 'READY')
    warnings.push(current.engine === 'BLOCKED' ? t('已拦截') : current.engine === 'DEGRADED' ? t('运行异常') : t('恢复中'));
  return warnings;
}

export function TerminalSwitch({ onWarnings }: { onWarnings: (warnings: string[]) => void }) {
  const language = useLanguage();
  const [current, setCurrent] = useState<Terminal>();
  const [other, setOther] = useState<Terminal>();
  const [offline, setOffline] = useState(false);
  const [peerUnavailable, setPeerUnavailable] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const owner = getAuthUser();
  const token = getAuthToken();

  useEffect(() => {
    let request: AbortController | undefined;
    let pinned: Terminal | undefined;
    async function load() {
      request?.abort();
      const controller = new AbortController();
      request = controller;
      const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(6000)]);
      try {
        const view = await terminalStatus(owner, token, undefined, signal);
        if (signal.aborted) return;
        pinned = view;
        setCurrent(view);
        setOffline(false);
      } catch {
        if (controller.signal.aborted) return;
        setOffline(true);
      }
      const peerToken = otherToken(owner);
      if (pinned?.paired && peerToken && pinned.mode !== 'DISABLED') {
        try {
          const peer = await terminalStatus(owner, peerToken, pinned.mode === 'LIVE' ? 'DEMO' : 'LIVE',
            AbortSignal.any([controller.signal, AbortSignal.timeout(6000)]));
          if (!controller.signal.aborted) { setOther(peer); setPeerUnavailable(false); }
        } catch {
          if (!controller.signal.aborted) { setOther(undefined); setPeerUnavailable(true); }
        }
      } else { setOther(undefined); setPeerUnavailable(false); }
    }
    setCurrent(undefined);
    setOther(undefined);
    void load();
    const timer = window.setInterval(load, 15000);
    return () => { clearInterval(timer); request?.abort(); };
  }, [owner, token]);

  const activeWarnings = currentWarnings(current, offline);
  useEffect(() => {
    onWarnings(currentWarnings(current, offline));
  }, [current, offline, language, onWarnings]);

  useEffect(() => {
    if (!error) return;
    const timer = window.setTimeout(() => setError(''), 4500);
    return () => window.clearTimeout(timer);
  }, [error]);

  if (!current || current.mode === 'DISABLED') {
    return <span role="status" className="text-xs text-muted">{offline ? t('盘面未核实') : current ? t('交易禁用') : t('核对盘面中')}</span>;
  }
  const live = current.mode === 'LIVE';
  const target = live ? t('模拟盘') : t('实盘');
  const active = live ? t('实盘') : t('模拟盘');
  const detail = !current.paired ? t('未接入') : !other ? peerUnavailable ? t('状态未知') : t('待连接')
    : t('{n} 运行 · {m} 持仓', { n: other.running, m: other.holding });
  const alerts = other?.alerts.map(alertLabel) ?? [];
  const engine = other && (other.engine === 'EMERGENCY_STOP' ? t('紧急停止')
    : other.engine === 'BLOCKED' ? t('已拦截') : other.engine === 'DEGRADED'
      ? t('运行异常') : other.engine === 'READY' ? t('引擎就绪') : t('恢复中'));
  const warning = other && (alerts[0] || (other.engine !== 'READY' ? engine : !other.bound ? t('未绑定')
    : other.pending > 0 ? t('待处理') + ' ' + other.pending : ''));
  const local = t('本地记录，持仓数量以交易所为准。');
  const summaries = [...new Set([engine, ...alerts, other && !other.bound && t('未绑定')].filter(Boolean))];
  const description = [target, detail, ...summaries, other && t('待处理') + ' ' + other.pending, other && local]
    .filter(Boolean).join(' · ');
  async function change(view: Terminal) {
    if (busy) return;
    if (!view.paired) {
      setError(t('当前服务未启用双盘。需要分别接入模拟盘和实盘服务。'));
      return;
    }
    setBusy(true);
    setError('');
    try {
      await switchTerminal(view);
    } catch {
      setBusy(false);
      setError(t('切换失败，仍在原盘。请重试。'));
    }
  }
  return (
    <div className="relative flex shrink-0 items-center">
      <div role="group" aria-label={t('当前操作盘面')} aria-busy={busy}
        className="grid h-8 grid-cols-2 items-stretch rounded-lg border border-line bg-sunken p-0.5 text-xs font-semibold">
        {(['DEMO', 'LIVE'] as const).map(mode => {
          const selected = current.mode === mode;
          const label = selected ? active : target;
          return <button type="button" key={mode} aria-label={label} aria-pressed={selected}
            aria-description={selected ? activeWarnings.join(' · ') : description}
            disabled={busy}
            onClick={() => { if (!selected) void change(current); }}
            className={cn('group/switch flex h-full min-w-[52px] items-center justify-center gap-1 whitespace-nowrap rounded-md px-2 leading-none transition-colors focus-visible:outline-2 focus-visible:outline-accent sm:min-w-[62px] sm:px-3',
              !selected ? 'text-muted hover:bg-raised hover:text-ink' : mode === 'LIVE'
                ? 'bg-down-soft text-down ring-1 ring-inset ring-down/25'
                : 'bg-raised text-ink ring-1 ring-inset ring-line')}>
            {busy && !selected ? <LoaderCircle size={14} className="animate-spin" /> : label}
            {!selected && !busy && <>
              {(alerts.length > 0 || peerUnavailable) && <i aria-hidden="true" className="size-1.5 rounded-full bg-warning" />}
              <span role="tooltip" className="pointer-events-none invisible fixed right-3 top-14 z-50 grid max-w-[calc(100vw-24px)] gap-1.5 whitespace-normal rounded-lg border border-line bg-raised p-3 text-left text-xs font-normal leading-4 text-muted shadow-lg group-hover/switch:visible group-focus-visible/switch:visible sm:absolute sm:right-0 sm:top-10 sm:w-64">
                <span className="font-semibold text-ink">{target} · {detail}</span>
                {other && <>
                  <span className={warning ? 'text-warning' : ''}>{summaries.join(' · ')}</span>
                  <span>{t('待处理')} {other.pending} · {local}</span>
                </>}
              </span>
            </>}
          </button>;
        })}
      </div>
      {error && <span role="alert" className="fixed right-3 top-14 z-50 max-w-[calc(100vw-24px)] rounded-lg border border-line bg-raised px-4 py-3 text-xs text-warning shadow-lg">{error}</span>}
    </div>
  );
}
