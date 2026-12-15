"""No entries. On confirmation, retire the observed position at the next open."""
from regime import FREE_FALL


def entries(f):
    return 0


def must_exit(confirmed):
    return confirmed == FREE_FALL
