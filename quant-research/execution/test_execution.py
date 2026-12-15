"""No private services, credentials or simulation broker are involved."""
import copy
import json
import unittest
import numpy as np

from research_v3 import (BASE, HOME, HERE, SWAPS, SPOTS, EARLY, LAST, Market, digest,
                         day_ids, read, aggregate, candidates)
from audit_v3 import verify_portfolio


class ConfirmationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.lock=json.loads((BASE/'freeze.json').read_text())
        cls.report=json.loads((BASE/'results/report.json').read_text())
        cls.rules=json.loads((HOME/'instruments.json').read_text())
        cls.five=[aggregate(read(s,'1m',EARLY,LAST,BASE/'raw')[0],5) for s in SWAPS+SPOTS]
        cls.days=day_ids(EARLY,len(cls.five[0]))

    def build(self,arr):
        m=[Market.build(symbol,arr[k],None,self.rules[symbol],{}) for k,symbol in enumerate(SWAPS)]
        return candidates(m,arr[2:],self.days)

    def test_no_future_input_for_all_variants(self):
        full=self.build(self.five)
        for name,(idx,_) in full.items():
            self.assertGreater(len(idx),0)
            for i in idx[::max(1,len(idx)//4)]:
                cut=[]
                for a in self.five:
                    # Reverse the order of subsequent real observations only.
                    changed=a.copy()
                    changed[i:]=a[i:][::-1]
                    cut.append(changed)
                other=self.build(cut)
                for x,y in zip(full[name][1],other[name][1]):
                    np.testing.assert_array_equal(x[:i+1],y[:i+1])

    def test_eligibility(self):
        self.assertFalse(self.report['ordersEnabled'])
        self.assertEqual(self.report['status'],'BLOCKED')
        for k,h in self.lock['code'].items():
            self.assertEqual(digest(HERE/k),h)
        for m in self.lock['folds']:
            self.assertLess(m['trainingStart'],m['testStart'])
            self.assertLess(m['testStart'],m['endExclusive'])
            good=[k for k,t in m['training'].items() if t['trades']>=8 and t['score']>0]
            self.assertEqual(m['selected'],max(good,key=lambda k:m['training'][k]['score']) if good else 'cash')

    def test_tampering_rejected(self):
        part=self.report['metrics'][0]
        ledger=BASE/'results/rolling.csv'
        for field in ('trades','sharpe','returnPct'):
            altered=copy.deepcopy(part)
            altered['strategy'][field]+=1
            with self.assertRaises(ValueError):
                verify_portfolio(1000,altered,ledger,self.report['choices'])
        with self.assertRaises(ValueError):
            verify_portfolio(1000,part,ledger,dict.fromkeys(self.report['choices'],'cash'))

    def test_prior_window_only(self):
        self.assertLessEqual(LAST,1630454400000)
        for m in self.report['earlier']:
            self.assertEqual(m['count'],90*1440)
            self.assertEqual(m['bar'],'1m')
