"""Free fall: always flat for new risk. Existing exits are handled by backtest.outcome."""
import numpy as np


def entry(m, volume_ratio, cost):
    return np.zeros(len(volume_ratio),dtype=np.int8), np.zeros(len(volume_ratio))
