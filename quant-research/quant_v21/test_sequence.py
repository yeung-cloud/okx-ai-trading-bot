"""Offline timing and state invariants, independent of the local archive files."""
from copy import deepcopy
import unittest

from . import focus


class ContinuousTest(unittest.TestCase):
    def setUp(self):
        # A skip precedes a valid event. The original timer would also allow a trade at 2000.
        self.group = [{"at":x, "timer":x in (0,2000), "event":x not in (0,2000)}
                      for x in (0,60,100,110,150,2000)]
        self.rows = [dict(at=x["at"], posts=int(x["at"] in (100,110,2000))) for x in self.group]
        skip = "null/SKIP_OVEREXTENDED/112/27/TREND/true/1"
        for row in self.rows:
            side = "OPEN_LONG" if row["posts"] else "SKIP_OVEREXTENDED"
            row.update(signal="LONG/null/112/27/TREND/true/1" if row["posts"] else skip,
                       semantics=f"101|score|{side}|{row['at']}",side="buy" if row["posts"] else None)

        def trial(due,indices,delivered):
            evaluations=[]
            for index in indices:
                row = self.rows[index]
                at = row["at"]
                timer = self.group[index]["timer"]
                evaluations.append(dict(at=at,timer=timer,signal=row["signal"],
                        decision=row["semantics"].split("|")[2],posts=row["posts"],
                        nextAt=at+60000 if timer and not row["posts"] else due))
            last=self.rows[indices[-1]]
            return {"from":0,"to":2000,"due":due,"evaluations":evaluations,
                    "plans":len(indices),"delivered":delivered,"posts":last["posts"],
                    "checks":last["posts"],"protection":last["posts"]*5,"semantics":last["semantics"]}

        self.samples=dict(V1=[trial(0,[0],2),trial(50,[5],2),trial(100,[5],2),trial(2000,[5],2)],
                          V2=[trial(0,[0],6),trial(50,[1,2],3),trial(100,[2],3),trial(2000,[5],6)])

    def test_retains_regular_cooldown_and_all_authorized_timer_orders(self):
        result=focus.series(self.group,self.rows,self.samples)
        self.assertEqual(result["preserved"],3)
        self.assertEqual(result["additional"],0)
        self.assertEqual(result["profiles"]["midpoint"]["V2"]["plans"],2)
        self.assertEqual(result["profiles"]["midpoint"]["V2"]["postAt"],100)
        self.assertEqual(result["profiles"]["midpoint"]["V1"]["postAt"],2000)
        self.assertIsNone(result["profiles"]["left"]["V2"]["postAt"])

    def test_wrong_state_or_changed_decision_invalidates_a_sequence(self):
        for change in ("signal","decision","nextAt","at","timer","posts"):
            samples=deepcopy(self.samples)
            samples["V2"][1]["evaluations"][0][change]=None
            with self.subTest(change=change), self.assertRaises(ValueError):
                focus.series(self.group,self.rows,samples)
        for key,value in (("due",80),("from",1),("to",1999),("plans",1),("posts",0),
                          ("checks",0),("protection",4),("delivered",2),("semantics","changed")):
            samples=deepcopy(self.samples)
            samples["V2"][1][key]=value
            with self.subTest(key=key), self.assertRaises(ValueError):
                focus.series(self.group,self.rows,samples)

    def test_neither_an_extra_cooldown_nor_a_missing_trial_can_hide_a_loss(self):
        samples=deepcopy(self.samples)
        samples["V2"][1]["evaluations"] = samples["V2"][1]["evaluations"][:1]
        samples["V2"][1].update(plans=1,posts=0,checks=0,protection=0,delivered=6)
        with self.assertRaises(ValueError):
            focus.series(self.group,self.rows,samples)
        for version in ("V1","V2"):
            samples=deepcopy(self.samples)
            samples[version].pop()
            with self.assertRaises(ValueError):
                focus.series(self.group,self.rows,samples)

    def test_no_eligible_middle_event_cannot_set_a_ready_clock(self):
        for row in self.rows[1:-1]:
            row["posts"]=0
        with self.assertRaises(ValueError):
            focus.series(self.group,self.rows,self.samples)

    def test_elapsed_profile_requires_positive_time_and_protection_and_counts_late_submissions(self):
        row=self.rows[2]
        paced=dict(receiptNs=[0,60000000,100400000],admitted=3,plans=2,posts=1,checks=1,protection=5,initialChecks=1,
                   decision="OPEN_LONG",signal=row["signal"],semantics=row["semantics"],side="buy",
                   type="post_only",lastEvalNs=101000000,lastDecisionNs=102000000,
                   postNs=105000000,protectedNs=112000000,risk="")
        r=focus.check_paced(self.group,self.rows,"V2",50,paced)
        self.assertEqual(r["inFirstRun"],True)
        self.assertTrue(r["sameAsFirst"])
        self.assertEqual(r["matchedInputAt"],100)
        self.assertEqual(r["readyToPostMs"],4.6)
        self.assertEqual(r["firstProtectionMs"],7)
        self.assertEqual(r["maxFeedLagMs"],0.4)
        late=focus.check_paced(self.group,self.rows,"V2",50,{**paced,"postNs":111000000})
        self.assertEqual(late["inFirstRun"],False)
        for change in (dict(postNs=50000000),dict(checks=0),dict(admitted=4),dict(posts=2),
                       dict(initialChecks=0),dict(protection=4),dict(protection=0),dict(lastEvalNs=49000000),dict(protectedNs=104000000),
                       dict(receiptNs=[0,59000000,100400000])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                focus.check_paced(self.group,self.rows,"V2",50,{**paced,**change})

    def test_paced_absence_is_not_reported_as_a_zero_millisecond_order(self):
        row=self.rows[0]
        paced=dict(receiptNs=[0,60000000,100000000,110000000,150000000,2000000000],
                   admitted=2,plans=1,posts=0,checks=0,protection=0,initialChecks=0,risk="",
                   decision="SKIP_OVEREXTENDED",signal=row["signal"],semantics=row["semantics"],
                   lastEvalNs=300000,lastDecisionNs=400000)
        r=focus.check_paced(self.group,self.rows,"V1",0,paced)
        self.assertIsNone(r["readyToPostMs"])
        self.assertIsNone(r["firstProtectionMs"])
        self.assertFalse(r["inFirstRun"])
        for change in (dict(postNs=1),dict(admitted=6),dict(receiptNs=paced["receiptNs"][:-1])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                focus.check_paced(self.group,self.rows,"V1",0,{**paced,**change})
