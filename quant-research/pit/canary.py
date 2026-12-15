"""Compare snapshots before and after perturbing future inputs."""
from itertools import zip_longest

from .view import PointInTimeView


def assert_same_prefix(baseline: PointInTimeView, perturbed: PointInTimeView) -> None:
    if baseline.as_of != perturbed.as_of:
        raise AssertionError("as_of differs")
    for field in ("closed", "events"):
        pairs = zip_longest(getattr(baseline, field), getattr(perturbed, field))
        for index, (left, right) in enumerate(pairs):
            if left != right:
                raise AssertionError(f"{field}[{index}] differs at {baseline.as_of.isoformat()}")
