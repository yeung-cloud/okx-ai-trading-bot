"""Half normal risk AND half reference size. The risk layer enforces both."""
from strategies import calm

MINUTES = 30


def entries(f):
    return calm.entries(f,24)


def levels(direction, entry, atr, previous, mean):
    return entry-direction*2.5*atr, entry+direction*3.75*atr
