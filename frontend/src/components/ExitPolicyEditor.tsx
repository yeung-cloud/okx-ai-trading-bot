import { useEffect, useState } from 'react';
import { quantApi, type ExitOverrides, type FixedExitPolicy, type ResolvedExitPolicy } from '../api/quantApi';
import { t } from '../i18n';
import { Field, Input, SelectInput } from './ui/field';

type Setting = { key: keyof FixedExitPolicy; label: string; options?: string[]; integer?: boolean };
const settings: Setting[] = [
  { key: 'rPct', label: '初始止损距离 (%)' },
  { key: 'tp1R', label: 'TP1 目标 (R)' }, { key: 'tp2R', label: 'TP2 目标 (R)' },
  { key: 'tp3R', label: 'TP3 目标 (R)' },
  { key: 'tp1Pct', label: 'TP1 平仓比例 (%)' }, { key: 'tp2Pct', label: 'TP2 平仓比例 (%)' },
  { key: 'stage1LockR', label: '触及 TP1 后锁盈 (R)' },
  { key: 'stage2LockR', label: '触及 TP2 后锁盈 (R)' },
  { key: 'feePct', label: '备用单边 Taker 费率 (%)' }, { key: 'slipPct', label: '单边滑点 (%)' },
  { key: 'liquidationBufferPct', label: '强平价安全距离 (%)' },
  { key: 'singleTpLevel', label: '小仓位单档止盈', options: ['1', '2', '3'] },
  { key: 'postOnlyMaxRetries', label: '只挂单最大重试次数', integer: true },
  { key: 'postOnlyMaxDeviationPct', label: '只挂单最大偏离 (%)' },
  { key: 'tp1Type', label: 'TP1 委托类型', options: ['POST_ONLY', 'MARK_MARKET'] },
  { key: 'tp2Type', label: 'TP2 委托类型', options: ['POST_ONLY', 'MARK_MARKET'] },
];

const sources: Record<string, string> = {
  SYSTEM: '系统默认', SYMBOL: '合约覆盖', AGENT: 'Agent 覆盖',
  SYSTEM_FALLBACK: '系统备用费率', SYMBOL_FALLBACK: '合约备用费率', AGENT_FALLBACK: 'Agent 备用费率',
};
const orderTypes: Record<string, string> = { POST_ONLY: '只挂单', MARK_MARKET: '标记价触发市价' };

export function ExitPolicyEditor({ symbol, overrides, onChange }: {
  symbol: string; overrides: ExitOverrides; onChange: (overrides: ExitOverrides) => void;
}) {
  const instrument = symbol.trim().toUpperCase();
  const [expanded, setExpanded] = useState(false);
  const [defaults, setDefaults] = useState<ResolvedExitPolicy | null>(null);
  const [error, setError] = useState(false);

  useEffect(() => {
    let active = true;
    setDefaults(null);
    setError(false);
    if (!expanded || !instrument) return;
    const timer = window.setTimeout(() => {
      quantApi.exitPolicyDefaults(instrument).then((result) => {
        if (active) setDefaults(result);
      }).catch(() => { if (active) setError(true); });
    }, 250);
    return () => { active = false; window.clearTimeout(timer); };
  }, [expanded, instrument]);

  function update(key: keyof FixedExitPolicy, value: string) {
    const next = { ...overrides };
    if (value === '') delete next[key];
    else next[key] = value;
    onChange(next);
  }

  return (
    <details onToggle={(event) => setExpanded(event.currentTarget.open)} className="rounded-[20px] border border-line bg-raised p-4 sm:rounded-[24px] sm:p-6">
      <summary className="cursor-pointer font-semibold text-ink">{t('三档止盈和分段止损（选填）')}</summary>
      <p className="mt-2 text-[12px] text-muted">{t('手填值优先。留空时按程序规则和合约默认值计算，开仓前冻结。参数冲突时跳过开仓。')}</p>
      {error && <p role="alert" className="mt-2 text-down">{t('无法读取合约默认值')}</p>}
      <div className="mt-4 grid gap-4 sm:grid-cols-2">
        {settings.map(({ key, label, options, integer }) => {
          const value = overrides[key] ?? '';
          const inherited = defaults?.policy[key];
          const source = value ? (key === 'feePct' ? 'AGENT_FALLBACK' : 'AGENT') : defaults?.sources[key];
          const hint = source ? t(sources[source] ?? source) : undefined;
          const labelFor = (item: string) => t(orderTypes[item] ?? item);
          return (
            <Field key={key} label={t(label)} hint={hint}>
              {options ? (
                <SelectInput value={value} onChange={(e) => update(key, e.target.value)}>
                  <option value="">{t('继承')}{inherited != null ? ' · ' + labelFor(String(inherited)) : ''}</option>
                  {options.map((option) => <option key={option} value={option}>{labelFor(option)}</option>)}
                </SelectInput>
              ) : (
                <Input type="number" min="0" step={integer ? '1' : 'any'} value={value}
                  placeholder={inherited != null ? String(inherited) : undefined}
                  onChange={(e) => update(key, e.target.value)} />
              )}
            </Field>
          );
        })}
      </div>
      <p className="mt-3 text-[12px] text-muted">{t('TP3 平掉剩余仓位。TP3 和所有止损均由标记价触发市价委托。')}</p>
      <p className="mt-1 text-[12px] text-muted">{t('费率、滑点及委托设置留空时继承合约或系统设置。账户 Taker 费率查询失败时使用备用费率。')}</p>
    </details>
  );
}
