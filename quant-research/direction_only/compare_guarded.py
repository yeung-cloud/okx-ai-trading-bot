"""Control study only. Keep the original choice and the baseline ledger for comparison."""
from pathlib import Path
import argparse
import json
from tempfile import TemporaryDirectory

from decide import HERE,HOME,V10,e,decide,capped,MINUTE
from study_v11 import evaluate,locked_keys,FIRST,END
from guarded import guarded


def run(folder):
    m,spot,days,src = e.inputs()
    lock = json.loads((HOME/'freeze.json').read_text())
    extra = json.loads((HOME/'guarded-freeze.json').read_text())
    if lock['sources']!=[s['sha256'] for s in src] or extra['rule']!=e.digest(HERE/'guarded.py'):
        raise ValueError('data or rule changed')
    p,early,late,choices,history = decide(m,days,e.START)
    if json.loads((HOME/'results/training.json').read_text())!=history:
        raise ValueError('training changed')
    choices['guarded'] = guarded(p,choices)
    original = {row['key']:row for row in json.loads((V10/'results/report.json').read_text())['metrics']}
    paired = {key:locked_keys(folder,key,m,p,early,choices,original[key]) for key in ('rolling','recent')}
    inputs = m,spot,days,p,early,late
    def day(s):
        return (e.utc(s)-e.START)//MINUTE
    runs = []
    for key,title,left,right,scale in [('rolling','分状态确认',FIRST,END,1),
        ('bear','2022 年',day('2022-01-01'),day('2023-01-01'),1),
        ('stress','双倍成本',FIRST,END,2),('later','2023 年起',day('2023-01-01'),END,1),
        ('recent','12 月 1 至 13 日',END,len(days)*5,1)]:
        runs.append(evaluate(folder,key,title,inputs,choices['guarded'],left,right,scale))
    e.write(folder/'report.json',dict(status='BLOCKED',ordersEnabled=False,metrics=runs,
            reasons=e.reasons(runs),config=capped(e.CFG),paired=paired,
            freezeSha256=e.digest(HOME/'guarded-freeze.json')))


if __name__=='__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--out',type=Path,default=HOME/'guarded')
    dest = parser.parse_args().out
    if dest.exists():
        raise SystemExit('Choose a fresh directory')
    with TemporaryDirectory(dir=dest.parent) as tmp:
        stage = Path(tmp)/'results'
        stage.mkdir()
        run(stage)
        stage.rename(dest)
