"""Run an offline exam and independent audit. Result folders cannot enable orders."""
from datetime import datetime, timezone
import argparse
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory

from attrition import attribute
from audit import audit
from exam import HOME, ROOT, main as run_exam
from risk import load_config
from scout import verify


def run():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--config',type=Path,default=HOME/'fund-config.json')
    p.add_argument('--out',type=Path)
    p.add_argument('--download',action='store_true',help='fetch missing public OKX files')
    args=p.parse_args()
    stamp=datetime.now(timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    out=args.out or ROOT/('study-'+stamp)
    if out.exists():
        p.error('choose a new output directory to preserve prior evidence')
    cfg=load_config(args.config)
    if args.download:
        for program in (['feed.py','--spot','--bar','1Dutc'],['feed.py'],['scout.py']):
            subprocess.run([sys.executable,'-B',*program],cwd=HOME,check=True)
    verify()
    out.parent.mkdir(parents=True,exist_ok=True)
    # Only publish the directory after both independent checks complete.
    with TemporaryDirectory(dir=out.parent) as d:
        work=Path(d)/'results'
        run_exam(cfg,work,True)
        for name,fn in [('audit',audit),('attrition',attribute)]:
            data=fn(work)
            (work/(name+'.json')).write_text(json.dumps(data,indent=2,ensure_ascii=False,allow_nan=False)+'\n')
        work.rename(out)
    print('Audit finished. Trading remains disabled.',out)


if __name__=='__main__':
    run()
