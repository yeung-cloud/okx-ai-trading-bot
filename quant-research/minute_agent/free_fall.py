"""No new exposure while the hourly emergency filter is active."""
import numpy as np


def find(x):
    return np.zeros(len(x.close),dtype=np.int8), np.zeros(len(x.close))
