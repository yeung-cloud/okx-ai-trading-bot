"""Compare snapshots before and after perturbing future inputs."""
from collections.abc import Iterable
from itertools import zip_longest

from .view import PointInTimeView


def assert_same_sequence(field: str, baseline: Iterable, perturbed: Iterable, *, context: str = "") -> None:
    """Compare ordered observations, including missing steps, and identify the first difference."""
    missing = object()
    for index, (left, right) in enumerate(zip_longest(baseline, perturbed, fillvalue=missing)):
        if left != right:
            raise AssertionError(f"{field}[{index}] differs{context}")


def assert_same_prefix(baseline: PointInTimeView, perturbed: PointInTimeView) -> None:
    if baseline.as_of != perturbed.as_of:
        raise AssertionError("as_of differs")
    for field in ("closed", "events"):
        assert_same_sequence(field, getattr(baseline, field), getattr(perturbed, field),
                             context=f" at {baseline.as_of.isoformat()}")
