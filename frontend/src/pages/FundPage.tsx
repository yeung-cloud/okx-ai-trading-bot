import { Download, FileChartColumn, LockKeyhole } from 'lucide-react';
import { useEffect, useState, useSyncExternalStore, type FormEvent } from 'react';
import { useNotify } from 'react-admin';
import { getAuthUser, subscribeAuthChange } from '../api/auth';
import { quantFetch } from '../api/http';
import { PageHeader, PageShell } from '../components/PageShell';
import { PanelState } from '../components/PanelState';
import { LabResults } from '../components/LabResults';
import { isLabReport, type LabReport } from '../lib/quantLab';
import { Alert } from '../components/ui/alert';
import { Button } from '../components/ui/button';
import { Field, Input } from '../components/ui/field';
import { Table, TableBody, TableCell, TableHead, TableRow } from '../components/ui/table';
import { getLanguage, t, useLanguage } from '../i18n';
import { isReport, limits, previewLimit, toDraft, validate, type FundConfig, type FundDraft, type Report } from '../lib/fund';

type Status = { mode: string; ordersEnabled: boolean; exam: string; brake: string | null; reviewRequested: boolean };
const panel = 'min-w-0 rounded-[20px] border border-line bg-raised p-4 sm:rounded-[24px] sm:p-6';
const heading = 'font-serif text-[20px] font-medium leading-7 tracking-[-0.02em] text-ink';
const hint = 'text-[13px] leading-5 text-muted';

function number(n: number, digits = 8) {
  return n.toLocaleString(getLanguage(), { maximumFractionDigits: digits });
}

function exportConfig(config: FundConfig) {
  const blob = new Blob([JSON.stringify(config, null, 2)], { type: 'application/json' });
  const link = document.createElement('a');
  link.download = 'fund-v' + config.version + '.json';
  link.href = URL.createObjectURL(blob);
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
}

function ConfigForm({ config, onSave }: { config: FundConfig; onSave: (value: FundConfig) => void }) {
  const notify = useNotify();
  const [draft, setDraft] = useState<FundDraft>(() => toDraft(config));
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const input = validate(draft, config.version);
  const changed = JSON.stringify(draft) !== JSON.stringify(toDraft(config));
  const canSave = !saving && (changed || config.version === 0) && typeof input !== 'string';

  async function save(event: FormEvent) {
    event.preventDefault();
    if (!canSave) return;
    setSaving(true);
    setError('');
    try {
      const result = await quantFetch<FundConfig>('/fund/config', {
        method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(input),
      });
      if (result?.version !== config.version + 1 || typeof validate(toDraft(result), result.version) === 'string')
        throw new Error(t('配置响应异常，请重新加载'));
      onSave(result);
      notify(t('基金参数已保存'), { type: 'success' });
    } catch (e) {
      setError(e instanceof Error ? e.message : t('保存失败'));
    } finally {
      setSaving(false);
    }
  }

  return (
    <form onSubmit={save} className={panel}>
      <div className="mb-5 flex flex-wrap items-center justify-between gap-2">
        <h2 className={heading}>{t('模拟参数')}</h2>
        <span className="rounded-full bg-sunken px-2.5 py-1 text-xs text-muted">
          {changed ? t('未保存') : config.version === 0 ? t('初始设置') : 'v' + config.version}
        </span>
      </div>
      <fieldset className="min-w-0" disabled={saving}>
        <div className="grid grid-cols-2 gap-3 sm:grid-cols-4">
          <Field label={t('初始本金 (USDT)')} className="col-span-2">
            <Input inputMode="decimal" value={draft.capital} onChange={e => setDraft({ ...draft, capital: e.target.value })} />
          </Field>
          <Field label={t('最低杠杆') + ' (×)'}>
            <Input inputMode="numeric" value={draft.minLeverage} onChange={e => setDraft({ ...draft, minLeverage: e.target.value })} />
          </Field>
          <Field label={t('最高杠杆') + ' (×)'}>
            <Input inputMode="numeric" value={draft.maxLeverage} onChange={e => setDraft({ ...draft, maxLeverage: e.target.value })} />
          </Field>
        </div>
        <p className={'mt-2 ' + hint}>{t('动态杠杆影响保证金。名义敞口最多为当前净值的 1 倍。')}</p>
        <h3 className="mt-6 text-[15px] font-semibold">{t('亏损限额')}</h3>
        <p className={hint}>{t('每行可填金额或比例，同时填写时取较低值。预览仅按初始本金估算。')}</p>
        <div className="mt-2 divide-y divide-line">
          {limits.map(rule => {
            const preview = previewLimit(draft, rule);
            return (
              <fieldset key={rule.key} className="grid min-w-0 grid-cols-2 items-center gap-3 py-3 sm:grid-cols-[1.1fr_1fr_1fr_1fr]" aria-label={t(rule.title)}>
                <div>
                  <div className="text-sm font-semibold">{t(rule.title)}</div>
                  <div className="mt-0.5 text-xs text-muted">{t(rule.base)}</div>
                </div>
                {(['amount', 'percent'] as const).map(field => (
                  <Field key={field} label={field === 'amount' ? t('金额 (USDT)') : t('比例 (%)')} className="row-start-2 sm:row-auto">
                    <Input inputMode="decimal" placeholder="—" value={draft[rule.key][field]}
                      onChange={e => setDraft({ ...draft, [rule.key]: { ...draft[rule.key], [field]: e.target.value } })} />
                  </Field>
                ))}
                <div className="min-w-0 text-right" aria-live="polite">
                  <span className="block text-xs text-muted">{t('上限预览')}</span>
                  <span className="mt-1 block break-words text-[15px] font-semibold tabular-nums text-accent-ink">
                    {!preview ? '—' : preview.value < 1e-8 ? '< 0.00000001 U' :
                      (preview.strict ? '< ' : '') + number(preview.value) + ' U'}
                  </span>
                </div>
              </fieldset>
            );
          })}
        </div>
        <p className={hint}>{t('单笔风险须低于 1% 且不超过 200 U。日亏损达到 3% 或回撤达到 15% 即熔断。设置更低的限额会提前触发。')}</p>
        {typeof input === 'string' && <Alert severity="warning" className="mt-3">{t(input)}</Alert>}
        {error && <Alert severity="error" className="mt-3 break-words">{error}</Alert>}
        <div className="mt-5 flex flex-wrap items-center gap-2">
          <Button variant="primary" size="md" type="submit" disabled={!canSave}>
            {saving ? t('保存中') : t('保存基金参数')}
          </Button>
          <Button size="md" disabled={changed || typeof input === 'string'} onClick={() => typeof input !== 'string' && exportConfig(input)}>
            <Download size={15} />{t('导出配置')}
          </Button>
          {changed && <Button variant="quiet" onClick={() => { setDraft(toDraft(config)); setError(''); }}>{t('撤销修改')}</Button>}
        </div>
      </fieldset>
    </form>
  );
}

function StatusPanel({ status }: { status: Status | null | undefined }) {
  const research = status?.mode === 'RESEARCH_ONLY' && status.ordersEnabled === false;
  return (
    <aside className={panel}>
      <h2 className={heading}>{t('基金运行状态')}</h2>
      {research ? (
        <div className="my-4 rounded-xl bg-sunken p-3 text-[13px] leading-5">
          <div className="flex items-center gap-1.5 font-semibold"><LockKeyhole size={15}/>{t('仅研究 · 下单已锁定')}</div>
          <div className="mt-1 break-words text-muted">{t('策略验收')} · {status.exam === 'UNVERIFIED' ? t('未验证') : status.exam}</div>
          {status.brake && <p className="mt-2 break-words text-down">{t('熔断原因')} · {status.brake}</p>}
          {status.reviewRequested && <p>{t('等待人工复核')}</p>}
        </div>
      ) : status === undefined ? <PanelState loading /> : <Alert severity="warning" className="my-4">{t('授权状态未验证，禁止下单。')}</Alert>}
      <h3 className="text-sm font-semibold">{t('四种行情规则')}</h3>
      <p className={'mt-1 ' + hint}>{t('连续 3 根已收盘小时线确认切换。')}</p>
      <dl className="mt-2 divide-y divide-line text-[13px]">
        {[
          ['平稳', '跟随趋势，移动止损'], ['震荡', '在区间边缘入场，中轨退出'],
          ['紧张', '仓位减半，放宽止损距离'], ['急跌', '仅管理退出，禁止开仓'],
        ].map(([name, action]) => (
          <div key={name} className="flex items-baseline justify-between gap-3 py-2">
            <dt className="shrink-0 font-medium">{t(name)}</dt><dd className="text-right text-muted">{t(action)}</dd>
          </div>
        ))}
      </dl>
      <details className="mt-4 border-t border-line pt-4 text-[13px]">
        <summary className="cursor-pointer font-semibold">{t('七个岗位的分工')}</summary>
        <dl className="mt-3 grid grid-cols-[auto_1fr] gap-x-4 gap-y-2 text-xs">
          {[['SCOUT', '筛选信号'], ['REGIME', '识别行情'], ['QUANT', '研究策略'], ['SKEPTIC', '独立验证'],
            ['RISK', '检查风险和熔断'], ['ENGINEER', '维护执行程序'], ['AUDITOR', '核对成交与费用']].map(([name, role]) =>
            <div key={name} className="contents"><dt className="font-semibold">{name}</dt><dd className="text-muted">{t(role)}</dd></div>)}
        </dl>
      </details>
    </aside>
  );
}

type MarketReading = {
  symbol: string; confirmed: string; candidate: string; streak: number;
  return6h: number; amplitudeRatio: number; efficiency12h: number; blockedByRegime: boolean;
};
type Observations = { cutoff: string; expiresAt: string; markets: MarketReading[] };
const marketLabels: Record<string, string> = { calm: '平稳', ranging: '震荡', nervous: '紧张', free_fall: '急跌' };

function MarketObservation() {
  const [snapshot, setSnapshot] = useState<Observations>();
  const [loading, setLoading] = useState(false);
  const [warning, setWarning] = useState(false);
  async function refresh() {
    setLoading(true);
    setWarning(false);
    setSnapshot(undefined);
    try {
      const response = await quantFetch<Observations>('/fund/markets', { cache: 'no-store' });
      if (response?.markets?.length !== 2 || !(Date.parse(response.expiresAt) > Date.now())
          || !response.markets.every(m => marketLabels[m.confirmed] && marketLabels[m.candidate]
            && [m.return6h, m.amplitudeRatio, m.efficiency12h].every(Number.isFinite))) throw new Error();
      setSnapshot(response);
    } catch {
      setWarning(true);
    } finally {
      setLoading(false);
    }
  }
  useEffect(() => {
    if (!snapshot) return;
    const timer = setTimeout(() => {
      setSnapshot(undefined);
      setWarning(true);
    }, Math.max(0, Date.parse(snapshot.expiresAt) - Date.now()));
    return () => clearTimeout(timer);
  }, [snapshot]);
  return (
    <section className={panel}>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className={heading}>{t('小时行情观察')}</h2>
          <p className={hint}>{snapshot
            ? t('数据截至') + ' ' + new Date(snapshot.cutoff).toLocaleString(getLanguage(), { timeZone: 'UTC' }) + ' UTC'
            : t('读取 OKX 已收盘小时线，仅用于观察，不调用大模型。')}</p>
        </div>
        <Button variant="quiet" disabled={loading} onClick={refresh}>{loading ? t('读取中') : t('刷新行情')}</Button>
      </div>
      {warning && <Alert className="mt-3" severity="warning">{t('行情未能验证或已过期，请刷新。')}</Alert>}
      {snapshot && <div className="mt-4 grid gap-3 md:grid-cols-2">
        {snapshot.markets.map(m => <article key={m.symbol} className="rounded-xl bg-sunken p-4 text-sm">
          <div className="flex flex-wrap justify-between gap-2 font-semibold">
            <span>{m.symbol}</span><span>{t(marketLabels[m.confirmed])}</span>
          </div>
          <p className="mt-2">{t('近 6 小时')} {number(m.return6h * 100, 2)}% · {t('振幅')} {number(m.amplitudeRatio, 2)}× · {t('方向效率')} {number(m.efficiency12h, 3)}</p>
          <p className={'mt-1 ' + hint}>{m.candidate === m.confirmed ? t('状态已确认')
            : t('候选') + ' ' + t(marketLabels[m.candidate]) + ' ' + m.streak + '/3'}
            {m.blockedByRegime && ' · ' + t('行情禁止新增风险')}</p>
        </article>)}
      </div>}
    </section>
  );
}

function LocalReport() {
  const [data, setData] = useState<{ name: string; report: Report }>();
  const [lab, setLab] = useState<{ name: string; report: LabReport }>();
  const [reading, setReading] = useState(false);
  const [failed, setFailed] = useState(false);
  async function read(file: File) {
    setReading(true);
    setLab(undefined);
    setData(undefined);
    setFailed(false);
    try {
      if (file.size > 8 * 1024 * 1024) throw new Error();
      const report: unknown = JSON.parse(await file.text());
      if (isLabReport(report)) { setLab({ name: file.name, report }); return; }
      if (!isReport(report) || 'schema' in report && report.schema === 'quant-lab/v1') throw new Error();
      setData({ name: file.name, report });
    } catch {
      setFailed(true);
    } finally {
      setReading(false);
    }
  }
  return (
    <section className={panel}>
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className={heading}>{t('离线回测报告')}</h2>
          <p className={'mt-1 ' + hint}>{t('仅读取本地 JSON，不上传、不改变交易权限。报告可能采用其他版本的参数。')}</p>
        </div>
        <label className="inline-flex cursor-pointer items-center gap-2 rounded-full border border-line-strong px-4 py-2 text-[13px] font-medium hover:bg-sunken focus-within:ring-2 focus-within:ring-accent">
          <FileChartColumn size={15} />{reading ? t('读取中') : t('读取报告')}
          <input className="sr-only" type="file" accept=".json,application/json" disabled={reading} onChange={e => {
            const file = e.target.files?.[0];
            e.target.value = '';
            if (file) void read(file);
          }} />
        </label>
      </div>
      {failed && <Alert className="mt-3" severity="error">{t('请选择格式有效且不超过 8 MB 的回测报告 JSON。')}</Alert>}
      {lab && <LabResults {...lab} />}
      {data && (
        <>
          <p className="mt-5 break-words text-sm font-medium">{data.name} · {t('文件标记')} · {data.report.status}</p>
          {data.report.metrics.some(m => m.strategy.trades < 2) && (
            <Alert className="mt-3" severity="warning">{t('仅有一笔或没有交易时，夏普率无法证明策略有效。')}</Alert>
          )}
          {data.report.reasons.length > 0 && <Alert className="mt-3 break-words" severity="warning">
            <ul className="list-disc pl-4">{data.report.reasons.map((r, i) => <li key={i}>{r}</li>)}</ul>
          </Alert>}
          <div className="mt-5 overflow-x-auto">
            <Table className="min-w-[550px]">
              <TableHead><TableRow>
                <TableCell>{t('测试区间')}</TableCell><TableCell>{t('对象')}</TableCell>
                <TableCell align="right">{t('净收益率')}</TableCell><TableCell align="right">{t('夏普比率')}</TableCell>
                <TableCell align="right">{t('最大回撤')}</TableCell><TableCell align="right">{t('交易笔数')}</TableCell>
              </TableRow></TableHead>
              <TableBody>
                {data.report.metrics.map(({ period, strategy, benchmark }, i) => [strategy, benchmark].map((m, j) =>
                  <TableRow key={i + '-' + j} className={j === 0 ? 'border-transparent' : 'text-muted'}>
                    <TableCell className="break-words">{j === 0 ? period : ''}</TableCell>
                    <TableCell>{j === 0 ? t('策略') : t('买入持有')}</TableCell>
                    <TableCell align="right">{number(m.returnPct, 3)}%</TableCell>
                    <TableCell align="right">{j === 0 && strategy.trades < 2 ? t('样本不足') : m.sharpe === null ? '—' : number(m.sharpe, 3)}</TableCell>
                    <TableCell align="right">{number(m.drawdownPct, 6)}%</TableCell>
                    <TableCell align="right">{j === 0 ? strategy.trades : '—'}</TableCell>
                  </TableRow>))}
              </TableBody>
            </Table>
            {!data.report.metrics.length && <PanelState>{t('报告中没有可比较的结果')}</PanelState>}
          </div>
        </>
      )}
    </section>
  );
}

function FundWorkspace() {
  const [config, setConfig] = useState<FundConfig>();
  const [status, setStatus] = useState<Status | null>();
  const [retry, setRetry] = useState(0);
  const [statusRevision, setStatusRevision] = useState(0);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setError('');
    quantFetch<FundConfig>('/fund/config', { signal, cache: 'no-store' }).then(value => {
      if (!Number.isSafeInteger(value?.version) || value.version < 0 || typeof validate(toDraft(value), value.version) === 'string')
        throw new Error(t('配置响应异常，请重新加载'));
      if (!signal.aborted) setConfig(value);
    }).catch(e => {
      if (!signal.aborted) setError(e instanceof Error ? e.message : t('基金参数读取失败'));
    });
    return () => controller.abort();
  }, [retry]);
  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    setStatus(undefined);
    quantFetch<Status>('/fund/status', { signal, cache: 'no-store' }).then(value => {
      if (!signal.aborted) setStatus(value);
    }).catch(() => { if (!signal.aborted) setStatus(null); });
    return () => controller.abort();
  }, [retry, statusRevision]);

  return (
    <PageShell title={t('AI 量化基金')} maxWidth={1140}>
      <PageHeader title={t('AI 量化基金')} subtitle={t('BTC 与 ETH 永续合约 · 1 小时主周期。保存参数不会启动交易或调用大模型。')} />
      <div className="mt-6 grid min-w-0 gap-5">
        <div className="grid min-w-0 items-start gap-5 xl:grid-cols-[1.95fr_1fr]">
          {config ? <ConfigForm key={config.version} config={config} onSave={result => { setConfig(result); setStatusRevision(result.version); }} /> : error ?
            <Alert severity="error" className="break-words">{error} <Button onClick={() => setRetry(i => i + 1)}>{t('重试')}</Button></Alert>
            : <PanelState loading />}
          <StatusPanel status={status} />
        </div>
        <MarketObservation />
        <LocalReport />
      </div>
    </PageShell>
  );
}

export function FundPage() {
  useLanguage();
  const owner = useSyncExternalStore(subscribeAuthChange, getAuthUser);
  return <FundWorkspace key={owner} />;
}
