"""Confirmation rule tested after the initial V11 study. No extra filter on opportunities."""
import numpy as np
from decide import TREND,RANGE


def guarded(pools,choices):
    result = []
    for k,p in enumerate(pools):
        base = choices['baseline'][k]
        # Trend uses observed continuation rate. Ranges keep mean reversion
        # unless the long window, short window and feature model all disagree.
        adaptive = choices['adaptive'][k]
        agree = (choices['separate'][k]==adaptive)
        use = (p.regime==TREND)|((p.regime==RANGE)&agree)
        d = np.where(use,adaptive,base).astype(np.int8)
        if not np.array_equal(abs(d),abs(base)):
            raise ValueError('omitted opportunity')
        result.append(d)
    return result
