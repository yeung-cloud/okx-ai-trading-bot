"""Only cached public data. No connection to an exchange or a model."""
import hashlib
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import check
import study
from study import (BASE, CFG, RULES, HOME, Market, day_ids, iso, START, STEP, ROOT,
                   combine, generate, np, stamp, utc)
from rules import first_per_interval


class Frequency(unittest.TestCase):
    def test_custom_output_next_to_legacy_freeze_uses_matching_digest(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'pit-v1').mkdir()
            (root / 'frozen.json').write_bytes(b'legacy')
            (root / 'pit-v1/frozen.json').write_bytes(b'current')
            for expected in (b'legacy', b'current'):
                digest = hashlib.sha256(expected).hexdigest()
                self.assertEqual(check.frozen_bytes(root / 'custom', root, digest), expected)
            with self.assertRaisesRegex(ValueError, 'freeze checksum'):
                check.frozen_bytes(root / 'custom', root, '0'*64)

    def test_first_only_and_separate_intervals(self):
        side=np.zeros(96*2,int)
        side[[3,8,96,111]]=[1,-1,-1,1]
        out=first_per_interval(side)
        np.testing.assert_array_equal(np.flatnonzero(out),[3,96])
        self.assertEqual(out[3],1)
        self.assertEqual(out[96],-1)

    def test_frozen_parameters_and_splits(self):
        plan=json.loads((BASE/'frozen.json').read_text())
        self.assertEqual(plan['fingerprints'],stamp())
        self.assertEqual(plan['config'],CFG)
        self.assertFalse(plan['protocol']['ordersEnabled'])
        self.assertEqual(len(plan['folds']),60)
        for (a,b,c),fold in zip(study.periods(),plan['folds'],strict=True):
            self.assertEqual([fold[k] for k in ('train','test','endExclusive')],
                             [iso(START+i*STEP) for i in [a,b,c]])
            eligible=[name for name,s in fold['training'].items()
                      if s['score']>0 and s['trades']>=8]
            if eligible:
                self.assertEqual(fold['selected'],max(eligible,key=lambda k:fold['training'][k]['score']))
            else:
                self.assertEqual(fold['selected'],'cash')

    def test_no_shared_test_bars(self):
        for name,begin,test,end in study.SCHEMA['outside']:
            self.assertTrue(utc(begin)<=utc(test)<utc(end))
            self.assertTrue(utc(end)<=START or utc(test)>=study.END)

    def test_new_signals_only_depend_on_the_past(self):
        # Historical observations instead of artificial prices. Compare two
        # suffixes which share their entire history before each tested entry.
        inst=json.loads((HOME/'instruments.json').read_text())
        start=utc('2022-01-01')
        n=288*40
        days=day_ids(start,n)
        for sym in study.SWAPS:
            rows={}
            for path in (ROOT/sym/'5m').glob('*.json'):
                if start<int(path.stem)<start+(n+301)*STEP:
                    for bar in json.loads(path.read_bytes())['data']:
                        if bar[8]=='1':
                            rows[int(bar[0])]=[float(x) for x in bar[1:6]]
            bars=np.array([rows[start+i*STEP] for i in range(n)])
            def decisions(x):
                return generate(Market.build(sym,x,None,inst[sym],{}),days)
            original=decisions(bars)
            active=np.flatnonzero(np.any(np.stack(list(original.values())),axis=0))
            self.assertGreater(len(active),0)
            for cut in active[:10]:
                changed=bars.copy()
                changed[cut:]=bars[:n-cut]
                revised=decisions(changed)
                for name in RULES:
                    np.testing.assert_array_equal(revised[name][:cut+1],original[name][:cut+1])
            for name in RULES:
                self.assertTrue((np.count_nonzero(original[name].reshape(-1,96),axis=1)<=1).all())
                self.assertTrue(all(0<i%96<84 for i in np.flatnonzero(original[name])))


if __name__=='__main__':
    unittest.main()
