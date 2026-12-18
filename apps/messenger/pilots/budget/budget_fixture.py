# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic adapter for one short-lived, isolated runner. No real account or network API."""
import time

import conference_free_guard as guard
from test_conference_free_guard import START, LOAD, evidence, batch

# Count only the remaining tail of a simulated, already used grant in the kernel.
# There is no loop to refill a quota or to issue another receipt.
TEST_MAX = 16_384


def synthetic_trial(root, sample, prior, *, elapsed=time.monotonic):
    now = elapsed()
    return guard.Trial(root, prior, sample, LOAD, wall=lambda: START + elapsed() - now, elapsed=elapsed)


def synthetic_usage(sample, tail):
    guard.require(guard.integer(tail, 1, TEST_MAX), "Invalid test window")
    spent, extra = divmod(sample["approved_bytes"] - tail, len(guard.COUNTERS))
    return {k: spent + (i < extra) for i, k in enumerate(sorted(guard.COUNTERS))}


class FixtureWindow:
    """One receipt, one kernel grant, no renewals. Only cumulative accepted IP bytes enter step()."""

    def __init__(self, root, arm, disarm, *, elapsed=time.monotonic):
        self._root, self._arm, self._disarm, self._elapsed = root, arm, disarm, elapsed
        self._started = self._active = False
        self._previous = batch()
        self._remaining = 0
        self._trial = None

    def start(self, sample, used, ttl=8):
        guard.require(not self._started, "No second grant")
        self._started = True
        started = self._elapsed()
        guard.require(guard.integer(ttl, 1, LOAD["seconds"] - 2), "Unsafe expiry")
        self._trial = synthetic_trial(self._root, sample, evidence_at_start(), elapsed=self._elapsed)
        try:
            # Reserve durably before opening anything. Charge pre-existing synthetic usage first.
            limit = self._trial.account(sample, used)
            guard.require(0 < limit <= TEST_MAX, "No safe test balance")
            guard.require(self._elapsed() - started < 1, "Slow admission")
            self._remaining = limit
            self._ends = self._elapsed() + ttl
            self._active = True
            self._arm(limit, ttl)
            return limit
        except BaseException:
            self.close()
            raise

    def step(self, sample, read):
        guard.require(self._active, "Grant closed")
        try:
            guard.require(self._elapsed() < self._ends, "Kernel window expired")
            meters = read()
            guard.require(type(meters) is dict and meters.keys() == guard.COUNTERS and
                          all(guard.integer(n, self._previous[k], TEST_MAX) for k, n in meters.items()),
                          "Missing, invalid or reset directional meter")
            delta = {k: meters[k] - self._previous[k] for k in guard.COUNTERS}
            remaining = self._trial.account(sample, delta)
            guard.require(self._elapsed() < self._ends, "Kernel window expired during observation")
            guard.require(remaining == self._remaining - sum(delta.values()), "Inconsistent reservation")
            self._previous = dict(meters)
            self._remaining = remaining
            if remaining == 0:
                self.close()
            return remaining
        except BaseException:
            self.close()
            raise

    def close(self):
        try:
            if self._active:
                self._active = False
                self._disarm()
        finally:
            if self._trial is not None:
                self._trial.close()


def evidence_at_start():
    return dict(evidence(START), observed_at=START - 2)
