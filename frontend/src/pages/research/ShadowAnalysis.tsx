import { useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { PanelState } from '../../components/PanelState';
import { Alert } from '../../components/ui/alert';
import { Button } from '../../components/ui/button';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import {
  aiBadge, aiStatus, availableComparison, groupKeys, isOfflineShadow, modelSource, summaryMeans,
  type OfflineShadow, type Portfolio, type ShadowView,
} from '../../lib/shadow';
import { asset, hint, link, num, panel, Stats, time } from './shared';
import { Badge, bps, Card, chance, Delta, Facts, Grid, name, Pages, pct } from './ShadowShared';
import { shadowLink } from './ShadowSignals';
import { ShadowReport } from './ShadowReport';

export function Analysis({data}:{data:ShadowView}) {
  const s = data.summary;
  const means = summaryMeans(s);
  const [rejected,setRejected] = useState(false);
  const rows = data.rows.filter(r=>!rejected || r.stage==='REJECTED');
  const modeled=data.rows.filter(r=>r.flow?.quality.fundingAssumption==='MODELED_ZERO_FUNDING').length;
  return <>
    <Stats rows={[['信号样本',num(s.samples)],['三方配对',num(s.paired)],['AI 异议',num(s.disagreements)],['被拒信号',num(s.rejected)]]}/>
    {!!modeled && <Alert severity="warning">{t('按零资金费建模的信号')} · {num(modeled)}</Alert>}
    <Card title="同样本对照 · 30 分钟" note={t('可计分数按各自有效样本统计。均值只比较程序、数学和 AI 同时可计分的信号。没有三方配对时不展示均值。')}>
      <Grid headers={['来源','可计分数','同样本平均净收益 (bps)']} rows={[
        [t('程序'),num(s.scored),<Delta v={means[0]}/>],
        [t('数学'),num(s.mathScored),<Delta v={means[1]}/>],
        ['AI',num(s.aiScored),<Delta v={means[2]}/>],
      ]}/>
    </Card>
    <Card title="被拒信号反事实" note={t('按程序原方向核对拒绝后 30 分钟的净结果。拒绝没有产生真实交易，平价与缺失不计入错失或避损。')}>
      <Facts rows={[['拒绝总数',num(s.rejected)],['避免亏损',num(s.avoidedLosses)],['错失收益',num(s.missedGains)]]}/>
    </Card>
    <Card title="逐条对照 · 30 分钟" note={t('单位 bps。点击合约查看 15、30、60 分钟的多空和空仓结果。')}
      action={<Button variant={rejected?'primary':'ghost'} aria-pressed={rejected} onClick={()=>setRejected(!rejected)}>{t('仅被拒信号')}</Button>}>
      {rows.length?<Pages key={String(rejected)} items={rows}>{page=>
        <Grid headers={['合约','信号时点','阶段','状态','数学来源','程序','数学','AI','AI 意见','交易复盘']}
          rows={page.map(r=>{
            const c=r.comparisons.find(c=>c.minutes===30);
            const scored=c && availableComparison(c,data.asOf,r.asOf);
            const source=modelSource(r,data.asOf);
            return [<Link className={link} to={shadowLink(r)}>{asset(r.symbol)} · #{r.eventId}</Link>,
              time(r.asOf),name(r.stage),<Badge code={c?.status ?? 'MISSING'}/>,<Badge code={source}/>,
              <Delta v={scored?c.programBps:null}/>,<Delta v={scored && source==='ONLINE'?c.mathBps:null}/>,
              <Delta v={scored && aiStatus(r,data.asOf)==='VALID'?c.aiBps:null}/>,<Badge code={aiBadge(r,data.asOf)}/>,
              <Link className={link} to={'/replay?'+new URLSearchParams({decisionId:r.decisionId})}>{t('交易复盘')}</Link>];
          })}/>}
      </Pages>:<PanelState>{t('当前范围暂无影子信号。')}</PanelState>}
    </Card>
  </>;
}

export function Risk({portfolio:p}:{portfolio:Portfolio|null}) {
  if (!p) return <PanelState className={panel}>{t('没有可用的组合观测。')}</PanelState>;
  const weights=Object.entries(p.weights).sort((a,b)=>Math.abs(b[1])-Math.abs(a[1]));
  return <>
    <Card title="假设组合风险" action={<Badge code={p.status}/>}
      note={<>{t('每个合约取最新程序方向，按等名义金额构造。权重正值为多、负值为空，与真实持仓和账户权益无关。')}
        <br/>{t('数据截至')} {time(p.asOf,true)}</>}>
      <Facts rows={[
        ['合约数',num(p.positions)],['总敞口',num(p.grossPct,3,'%')],['净敞口',num(p.netPct,3,'%')],['集中度 HHI',num(p.hhi,5)],
        ['BTC / ETH 相关系数',num(p.btcEthCorrelation,4)],['配对样本',num(p.pairedSamples)],
        ['95% VaR',bps(p.var95Bps)],['95% ES',bps(p.es95Bps)],
        ['回撤',bps(p.drawdownBps)],['下跌压力',<Delta unit v={p.stressDownBps}/>],['上涨压力',<Delta unit v={p.stressUpBps}/>],
        ['收益窗口数',num(p.returnWindows)],
      ]}/>
      <p className={cn(hint,'mt-4')}>{t('HHI 越高表示越集中。VaR 表示损失分位数，ES 表示尾部平均损失。缺少历史时不估算。')}</p>
    </Card>
    <Card title="模拟权重">
      {weights.length?<Pages items={weights} size={16}>{page=>
        <ul className="grid gap-x-8 gap-y-3 sm:grid-cols-2">{page.map(([symbol,w])=>
          <li className="grid min-w-0 grid-cols-[minmax(0,1fr)_minmax(0,2fr)_5rem] items-center gap-2 text-[13px]" key={symbol}>
            <span className="break-all font-medium">{asset(symbol)}</span>
            <span className="relative flex h-3 items-center rounded-sm bg-sunken">
              <span className="absolute left-1/2 h-5 border-l border-line-strong"/>
              <span className={cn('absolute h-2 rounded-sm',w>=0?'left-1/2 bg-up':'right-1/2 bg-down')}
                style={{width:Math.abs(w)*50+'%'}}/>
            </span>
            <span className="text-right tabular-nums">{pct(w,4)}</span>
          </li>)}
        </ul>}
      </Pages>:<p className={hint}>{t('没有可用的组合观测。')}</p>}
    </Card>
  </>;
}

export function Offline() {
  const [file,setFile] = useState<{name:string;report:OfflineShadow}>();
  const [failed,setFailed] = useState(false);
  const request = useRef(0);
  const chooser = useRef<HTMLInputElement>(null);
  async function load(input?:File) {
    const ticket=++request.current;
    setFile(undefined);
    setFailed(false);
    if (!input) return;
    try {
      if (!input.size || input.size>8*1024*1024) throw new Error();
      const report:unknown=JSON.parse(await input.text());
      if (!isOfflineShadow(report)) throw new Error();
      if (ticket===request.current) setFile({name:input.name,report});
    } catch {
      if (ticket===request.current) setFailed(true);
    }
  }
  return <>
    <Card title="BTC / ETH 离线回放" note={t('仅在浏览器读取 shadow-replay/v2 JSON，最大 8 MB。不上传、不保存、不自动启用。')}>
      <div className="flex flex-wrap items-center gap-3">
        <input ref={chooser} hidden type="file" aria-label={t('选择离线报告')} accept=".json,application/json"
          onChange={e=>{void load(e.target.files?.[0]); e.target.value='';}}/>
        <Button variant="primary" onClick={()=>chooser.current?.click()}>{t('选择离线报告')}</Button>
        {file && <Button onClick={()=>void load()}>{t('移除报告')}</Button>}
      </div>
      {failed && <Alert className="mt-3" severity="error">{t('离线报告格式、样本数或只读标记不符，请核对原始文件。')}</Alert>}
      <Alert className="mt-4" severity="warning">{t('离线历史缺少逐笔 L2 和历史 AI 意见。手续费与滑点按模型估算，无法据此证明真实成交。')}</Alert>
      {file && <p className={cn(hint,'mt-3 break-all')}>{file.name} · {t('固定机会')} {num(file.report.opportunities)}
        <br/>{t('报告声明的来源摘要')} SHA-256 · {file.report.sourceSha256}</p>}
    </Card>
    {file && <>
      {'horizons' in file.report?<ShadowReport report={file.report}/>:
      <Card title="离线同样本对照" note={t('程序与数学按相同机会配对，净收益单位 bps。原始与校准后 Brier 使用相同样本。分组可能重叠。')}>
        <Alert severity="warning">{t('此文件仅有汇总，无法核对降频、仅换向和样本外表现。')}</Alert>
        <Grid headers={['分组','样本','程序计分','数学计分','配对样本','原始 Brier','校准 Brier','ECE','程序均值','数学均值','压力均值']}
          rows={groupKeys.map(key=>{
            const g=file.report.byGroup[key];
            return [name(asset(key)),num(g.total),num(g.scored),num(g.mathScored),num(g.paired),
              num(g.rawBrier,5),num(g.brier,5),chance(g.ece),
              <Delta v={g.paired?g.programMeanBps:null}/>,<Delta v={g.paired?g.mathMeanBps:null}/>,
              <Delta v={g.paired?g.stressMeanBps:null}/>];
          })}/>
      </Card>}
      <Risk portfolio={file.report.portfolio}/>
    </>}
  </>;
}
