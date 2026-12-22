import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from .report import parsed_wall, read_manifest, summarize_soak
from .metrics import WIDTHS


class EvidenceTest(unittest.TestCase):
    def test_reject_single_missing_or_shifted_phase(self):
        rows = [dict(width=str(w),phase=str(p),actualClose=str(w+.5),raw="2",legal="1",detected="1",
                     evaluated="1",posts="1",postMs="8",outcome="ALLOWED")
                for w in WIDTHS for p in range(35,2000,100)]
        self.assertEqual(parsed_wall(rows)["5000"]["posts"],20)
        for invalid in [rows[:-1],rows+[rows[-1]],rows[1:]+[dict(rows[0],phase="36")]]:
            with self.assertRaises(ValueError):
                parsed_wall(invalid)

    def test_only_complete_intact_measurement_sets_are_read(self):
        with TemporaryDirectory() as d:
            p = Path(d)/"trial"
            p.mkdir()
            for obj in [{},dict(schema="okx-execution/1",engine="V1",profiles=[],simulated=False)]:
                (p/"manifest.json").write_text(json.dumps(obj))
                with self.assertRaises(ValueError):
                    read_manifest(p,"V1")

    def test_thirty_minutes_cannot_be_inferred_from_annotations_or_partial_run(self):
        sample = dict(phase="COMPLETE",secondsRequested=1805)
        for rows in [[],[sample],[dict(phase="DRAINED",elapsedMs=1804999),sample]]:
            with self.assertRaises(ValueError):
                summarize_soak(rows)
