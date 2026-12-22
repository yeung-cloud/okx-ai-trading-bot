import { ExternalLink } from 'lucide-react';
import { TableCell, TableRow } from '../../components/ui/table';
import { t } from '../../i18n';
import { cn } from '../../lib/cn';
import { evidenceUrl, type Evidence, type Report } from '../../lib/research';
import { heading, hint, label, link, num, panel, ScrollTable, Tag, time } from './shared';

function Source({value,source}: {value?:string | null;source?:string | null}) {
  const url = evidenceUrl(value ?? null);
  if (!url) return <span>{source || '—'}</span>;
  return <a href={url} title={url} className={cn(link,'inline-flex items-center gap-1')}
    target="_blank" rel="noopener noreferrer nofollow">{source || new URL(url).hostname}<ExternalLink size={12}/></a>;
}

function Fields({items,cited=[]}: {items:Evidence[];cited?:string[]}) {
  return <ScrollTable limit headers={['编号','字段','值','状态','观测时间','可用时间','来源']}>
    {items.map((e,i)=><TableRow key={i} className={cited.includes(e.id)?'bg-accent-soft':undefined}>
      <TableCell>{e.id}</TableCell><TableCell>{label(e.field)}</TableCell>
      <TableCell className="max-w-[280px] whitespace-normal break-all">{e.value ?? '—'}</TableCell>
      <TableCell><Tag code={e.status}/></TableCell><TableCell>{time(e.observedAt,true)}</TableCell>
      <TableCell>{time(e.availableAt,true)}</TableCell>
      <TableCell className="max-w-[240px] whitespace-normal break-all">{e.source || '—'}</TableCell>
    </TableRow>)}
  </ScrollTable>;
}

export function Analyst({report}: {report:Report}) {
  const {chain,narrative,ai} = report;
  const verified = ai.status === 'VALID' && report.mode === 'AI';
  return <>
    <section className={panel}>
      <div className="flex flex-wrap items-center gap-2">
        <h2 className={heading}>{t('分析师意见')}</h2>
        <Tag code={report.programDirection}/><span className={hint}>{t('程序方向')}</span>
        {verified ? <><Tag code={ai.direction}/><span className={hint}>AI · {num(ai.confidence,0,'%')}</span>
          {ai.dissent && <Tag code="DISSENT"/>}</> : <><Tag code={ai.status}/><span className={hint}>{t('规则摘要')}</span></>}
      </div>
      <p className={cn(hint,'mt-2 break-words')}>{t('证据截止')} {time(report.asOf,true)} · {t('生成于')} {time(report.generatedAt,true)} · {ai.promptVersion} {ai.model}</p>
      <p className={cn(hint,'mt-1')}>{t('意见仅供复盘，不参与下单、仓位调整或平仓。')}</p>
      <dl className="my-4 grid gap-2 text-[14px] leading-6 sm:grid-cols-2">
        {([
          ['支持证据',ai.support],['最强反方理由',[ai.counterargument]],['缺失信息',ai.missing],['失效条件',[ai.invalidation]],
        ] as [string,string[]][]).map(([title,list],i)=>
          <div key={title} className={cn('min-w-0 rounded-2xl bg-sunken p-4',i===1 && 'bg-warning-soft')}>
            <dt className={cn('mb-1 font-medium',i===1 && 'text-warning')}>{t(title)}</dt>
            <dd className="break-words">{list.length ? list.map((v,j)=><div key={j}>{v}</div>) : '—'}</dd>
          </div>)}
      </dl>
      <details className={hint}>
        <summary className="mb-3 cursor-pointer text-accent-ink">{t('核对证据')} · {ai.citations.join(' · ') || '—'}</summary>
        <Fields items={report.evidence} cited={ai.citations}/>
      </details>
    </section>
    <section className={panel}>
      <div className="flex flex-wrap items-center gap-2"><h2 className={heading}>{t('链上核验')}</h2><Tag code={chain.status}/></div>
      <p className={cn(hint,'mb-3 mt-1 break-all')}>{chain.chain || '—'} · {chain.address || t('没有已核验的合约地址')}</p>
      <Fields items={chain.mapping?[chain.mapping,...chain.fields]:chain.fields}/>
      {chain.observations?.length>0 && <details className={cn(hint,'mt-4')}>
        <summary className="mb-3 cursor-pointer text-accent-ink">{t('原始观测')} · {chain.observations.length}</summary>
        <Fields items={chain.observations}/>
      </details>}
    </section>
    <section className={panel}>
      <div className="flex flex-wrap items-center gap-2"><h2 className={heading}>{t('叙事溯源')}</h2><Tag code={narrative.status}/></div>
      <p className={cn(hint,'mt-1')}>{t('收录 {count} 条，独立来源 {sources} 个。未核实的消息不计入独立来源。',{
        count:narrative.articleCount,sources:narrative.independentCount,
      })}</p>
      {narrative.stories.map(story=>
        <div key={story.id} className="mt-3 border-t border-line pt-3 text-[13px] leading-6">
          <div className="flex flex-wrap items-center gap-2">
            <span className="font-semibold">{story.id}</span><Tag code={story.status}/>
            {ai.reviewOrigins.includes(story.id) && <span className="text-warning">{t('AI 建议复核源头')}</span>}
            <span className={hint}>{t('转载')} × {story.reposts}</span>
          </div>
          <div className="my-1 break-words text-[15px] font-medium">{story.title}</div>
          <div className="flex flex-wrap items-center gap-2 text-muted">
            <Source value={story.url} source={story.source}/><span>{time(story.observedAt,true)}</span>
            <span>{t('可用时间')} {time(story.availableAt,true)}</span>
          </div>
          {story.links.length>0 && <details className="mt-1">
            <summary className="cursor-pointer text-accent-ink">{t('查看传播路径')}</summary>
            {story.links.map((item,i)=><div key={i} className="mt-1 flex flex-wrap items-center gap-2 text-muted">
              <Source value={item.url} source={item.source}/><Tag code={item.status}/>
              <span>{t('观测时间')} {time(item.observedAt,true)}</span><span>{t('可用时间')} {time(item.availableAt,true)}</span>
              {item.originUrl && <span>{t('引用')} <Source value={item.originUrl}/></span>}
            </div>)}
          </details>}
        </div>)}
    </section>
  </>;
}
