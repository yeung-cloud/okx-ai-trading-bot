import { useState } from 'react';
import { t, useLanguage } from '../i18n';
import { periods, stressPeriod, type LabGroup, type LabReport, type Period } from '../lib/quantLab';
import { Alert } from './ui/alert';
import { Button } from './ui/button';
import { Table, TableBody, TableCell, TableHead, TableRow } from './ui/table';

const periodsText = { rolling: '主区间', training: '训练期', validation: '验证期', outOfSample: '样本外', recent: '补充期' };
const regimes = { trend: '趋势', range: '震荡', transition: '过渡', breakout: '突破' };
const display = (n?: number | null, digits = 3) => n == null ? '—' : n.toFixed(digits);
const percent = (n?: number) => n == null ? '—' : display(n) + '%';
const score = (n: number, total: number) => total ? n + '/' + total + ' · ' + (n * 100 / total).toFixed(2) + '%' : '—';

function Head({ labels }: { labels: string[] }) {
  return <TableHead><TableRow>{labels.map((label, i) =>
    <TableCell key={label} align={i ? 'right' : 'left'}>{t(label)}</TableCell>)}</TableRow></TableHead>;
}

export function LabResults({ name, report }: { name: string; report: LabReport }) {
  useLanguage();
  const [period, setPeriod] = useState<Period>('rolling');
  const [selected, setSelected] = useState('A');
  const [original, setOriginal] = useState(false);
  const groups = [...report.groups, ...report.ablations];
  const current = groups.find(g => g.id === selected) ?? groups[0];
  const fixed = current.fixed?.[period];
  const book = current.portfolio?.[period];
  const stress = stressPeriod[period];
  const sideKey = original ? 'byOriginalSide' : 'bySide';
  const matched = report.audit.reproduction;
  function label(row: LabGroup) {
    return <button type="button" className="inline-flex items-center gap-2 text-left hover:text-accent-ink"
      aria-pressed={selected === row.id} onClick={() => setSelected(row.id)}>
      <strong className={'rounded-lg px-2 py-1 ' + (selected === row.id ? 'bg-accent text-on-accent' : 'bg-sunken')}>
        {row.id}</strong>{t(row.name)}</button>;
  }
  return (
    <div className="mt-5 space-y-5">
      <div>
        <div className="flex flex-wrap items-center gap-2 text-sm">
          <strong className="break-all">{name}</strong>
          <span className="rounded-full bg-warning-soft px-2.5 py-1 text-xs text-warning">{t('研究专用 · 禁止下单')}</span>
        </div>
        <p className="mt-2 break-words text-xs text-muted">
          {report.universe.join(' · ')} · {t('基准逐笔匹配')} {matched.rolling.matched} / {matched.stress.matched} / {matched.recent.matched}
          {' '}({t('主区间、双倍成本、补充期')})
        </p>
      </div>
      {report.reasons.length > 0 && <Alert severity="warning">
        <ul className="list-disc pl-4">{report.reasons.map((reason, i) => <li key={i}>{t(reason)}</li>)}</ul>
      </Alert>}
      <div className="flex flex-wrap gap-2">{periods.map(key => <Button key={key} variant={period === key ? 'primary' : 'ghost'}
        aria-pressed={period === key} onClick={() => setPeriod(key)}>{t(periodsText[key])}</Button>)}</div>
      <h3 className="text-sm font-semibold">{t('固定机会方向对照')}</h3>
      <p className="text-xs leading-5 text-muted">{t('保留原有入场时间和机会。分母排除平价和缺失标签，因子缺失时沿用程序方向。选择方案即可查看多空明细。')}</p>
      <div className="overflow-x-auto">
        <Table className="min-w-[950px]">
          <Head labels={['方案', '固定机会', '可用', '改向', '15 分钟', '30 分钟', '60 分钟', '30 分钟净增命中']} />
          <TableBody>{groups.map(g => {
            const m = g.fixed?.[period];
            return <TableRow key={g.id} className={selected === g.id ? 'bg-sunken/50' : ''}>
              <TableCell>{label(g)}</TableCell>
              {m ? <>
                <TableCell align="right">{m.locked}</TableCell><TableCell align="right">{m.available}</TableCell>
                <TableCell align="right">{m.changed}</TableCell>
                {([15,30,60] as const).map(n => <TableCell key={n} align="right">
                  {score(m[`correct${n}`], m[`scored${n}`])}</TableCell>)}
                <TableCell align="right">{m.gained30 - m.lost30}</TableCell>
              </> : <TableCell colSpan={7} className="text-muted">{t('数据不足')} · {g.status === 'INSUFFICIENT_DATA' && t(g.reason)}</TableCell>}
            </TableRow>;
          })}</TableBody>
        </Table>
      </div>
      <h3 className="text-sm font-semibold">{t('连续账户回放')}</h3>
      <p className="text-xs leading-5 text-muted">{t('仓位、持仓时长和冷却会改变后续机会。金额单位为 USDT，双倍成本会重新计算仓位、手续费与滑点。')}</p>
      <div className="overflow-x-auto">
        <Table className="min-w-[1010px]">
          <Head labels={['方案', '笔数', '手续费', '滑点', '资金费', '净额', '净收益率', '最大回撤', '夏普比率', '双倍成本收益率', '验证门槛']} />
          <TableBody>{groups.map(g => {
            const m = g.portfolio?.[period];
            if (!m) return null;
            return <TableRow key={g.id}>
              <TableCell>{label(g)}</TableCell><TableCell align="right">{m.trades}</TableCell>
              {[m.fees, m.slippage, m.funding, m.net].map((v, i) => <TableCell align="right" key={i}>{display(v)}</TableCell>)}
              <TableCell align="right" className={m.returnPct < 0 ? 'text-down' : 'text-up'}>{percent(m.returnPct)}</TableCell>
              <TableCell align="right">{percent(m.drawdownPct)}</TableCell>
              <TableCell align="right">{m.trades < 2 ? '—' : display(m.sharpe, 2)}</TableCell>
              <TableCell align="right">{stress ? percent(g.portfolio?.[stress]?.returnPct) : '—'}</TableCell>
              <TableCell align="right">{g.passedValidation == null ? '—' : t(g.passedValidation ? '通过' : '未通过')}</TableCell>
            </TableRow>;
          })}</TableBody>
        </Table>
      </div>
      {current.status === 'INSUFFICIENT_DATA' ? <p className="text-sm">{current.id} · {t(current.reason)}</p> : fixed && book &&
        <div className="rounded-2xl bg-sunken/50 p-4">
          <div className="flex flex-wrap items-center gap-3">
            <h3 className="mr-auto text-sm font-semibold">{current.id} · {t('分行情多空明细')}</h3>
            <Button aria-pressed={!original} variant={original ? 'ghost' : 'primary'} onClick={() => setOriginal(false)}>{t('方案方向')}</Button>
            <Button aria-pressed={original} variant={original ? 'primary' : 'ghost'} onClick={() => setOriginal(true)}>{t('原始方向')}</Button>
          </div>
          <p className="my-3 text-xs text-muted">{t('30 分钟')} · {t('平价')} {fixed.flat30} · {t('缺失')} {fixed.missing30}
            {' · '}{t('延迟退出')} {book.delayedExits} · {t('零成交入场估价')} {book.unverifiedEntries}</p>
          <div className="overflow-x-auto">
            <Table className="min-w-[700px]">
              <Head labels={['市场状态', '方向', '固定机会', '15 分钟', '30 分钟', '60 分钟', '回放笔数', '回放净额']} />
              <TableBody>{Object.entries(regimes).flatMap(([key, text]) => ['long','short'].map(side => {
                const m = fixed.byRegime[key]?.[sideKey]?.[side], p = book.byRegime[key]?.[sideKey]?.[side];
                if (!m && !p) return null;
                return <TableRow key={key+side}>
                  <TableCell>{t(text)}</TableCell><TableCell align="right">{t(side === 'long' ? '做多' : '做空')}</TableCell>
                  <TableCell align="right">{m?.locked ?? '—'}</TableCell>
                  {([15, 30, 60] as const).map(n => <TableCell key={n} align="right">
                    {m ? score(m[`correct${n}`], m[`scored${n}`]) : '—'}</TableCell>)}
                  <TableCell align="right">{p?.trades ?? '—'}</TableCell>
                  <TableCell align="right">{display(p?.net)}</TableCell>
                </TableRow>;
              }))}</TableBody>
            </Table>
          </div>
        </div>}
    </div>
  );
}
