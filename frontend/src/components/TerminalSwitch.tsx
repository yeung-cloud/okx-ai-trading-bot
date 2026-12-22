import { useEffect, useState } from 'react';
import { getAuthToken, getAuthUser } from '../api/auth';
import { otherToken, switchTerminal, terminalStatus, type Terminal } from '../api/terminal';
import { t, useLanguage } from '../i18n';
import { cn } from '../lib/cn';
import { Dialog, DialogContent } from './ui/dialog';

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
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [password, setPassword] = useState('');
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
  function toggle(value: boolean) {
    if (busy) return;
    setPassword('');
    setError('');
    setOpen(value);
  }
  return (
    <Dialog open={open} onOpenChange={toggle}>
      <div aria-label={t('当前操作盘面')} className="flex items-stretch rounded-xl border border-line bg-sunken p-0.5 text-xs font-semibold">
        {(['DEMO', 'LIVE'] as const).map(mode => {
          const selected = current.mode === mode;
          return <button key={mode} type="button" aria-pressed={selected}
            aria-label={selected ? active : undefined}
            aria-description={selected ? activeWarnings.join(' · ') : undefined}
            onClick={() => { if (!selected) toggle(true); }} title={selected ? [active, ...activeWarnings].join(' · ') :
              [target, detail, engine, ...alerts, other && t('待处理') + ' ' + other.pending, other && local].filter(Boolean).join(' · ')}
            className={cn('flex min-h-7 flex-col items-center justify-center whitespace-nowrap rounded-[9px] px-2 leading-tight sm:px-3',
              selected ? mode === 'LIVE' ? 'bg-down text-white' : 'bg-ink text-canvas' : 'text-muted hover:text-ink')}>
            {mode === 'LIVE' ? t('实盘') : t('模拟盘')}
            {selected && activeWarnings.length > 0 && <span role="status" className="text-[10px]">⚠ {activeWarnings[0]}</span>}
            {!selected && <span role="status" className={cn('text-[10px] font-normal', warning && 'text-warning')}>
              {warning && <span className="block font-semibold">⚠ {warning}</span>}{detail}
            </span>}
          </button>;
        })}
      </div>
      <DialogContent title={t('切换到{target}', { target })}
        description={t('仅切换当前标签页。另一盘的 Agent、订单和持仓保护继续运行。')} className="max-w-[400px]" hideClose={busy}>
        <form onSubmit={async e => {
          e.preventDefault();
          if (busy || !current.paired) return;
          setBusy(true);
          setError('');
          try { await switchTerminal(current, password); }
          catch (reason) {
            setBusy(false);
            setPassword('');
            if ((reason as Error).message === 'EXPIRED') setOther(undefined);
            setError(t('目标盘登录或环境核验失败，仍在原盘。'));
          }
        }} className="space-y-4 text-sm">
          <p className={live ? 'text-muted' : 'font-medium text-down'}>
            {live ? t('模拟盘使用 OKX 模拟交易账户。') : t('实盘操作涉及真实资金，切换不会自动启动交易。')}
          </p>
          {!current.paired ? <p>{t('当前服务未启用双盘。需要分别接入模拟盘和实盘服务。')}</p>
            : other ? <div className="space-y-1"><p>{target} · {engine} · {other.bound ? t('已绑定') : t('未绑定')}</p>
              {alerts.length > 0 && <p role="status" className="font-semibold text-down">{alerts.join(' · ')}</p>}
              <p>{detail} · {t('待处理')} {other.pending}</p>
              <p className="text-xs text-muted">{local}</p></div>
              : <label className="block">{t('验证目标盘账号')} · {owner}
                <input type="password" className="mt-2 block w-full rounded-lg border border-line bg-canvas px-3 py-2"
                  autoComplete="current-password" required aria-label={t('目标盘登录密码')}
                  placeholder={t('目标盘登录密码')} value={password} onChange={e => setPassword(e.target.value)} />
              </label>}
          {error && <p role="alert" className="text-down">{error}</p>}
          <div className="flex justify-end gap-2">
            <button type="button" disabled={busy} className="rounded-lg border border-line px-4 py-2" onClick={() => toggle(false)}>{t('取消')}</button>
            {current.paired && <button type="submit" disabled={busy}
              className={cn('rounded-lg px-4 py-2 font-semibold disabled:opacity-50', live ? 'bg-ink text-canvas' : 'bg-down text-white')}>
              {busy ? t('核对盘面中') : t('确认切换到{target}', { target })}
            </button>}
          </div>
        </form>
      </DialogContent>
    </Dialog>
  );
}
