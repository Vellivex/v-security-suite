# SPDX-License-Identifier: GPL-3.0-or-later
"""Offline admission and shared-byte simulation. No cloud, firewall, or network driver."""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import stat
import threading
import time

from conference_capacity import estimate


PEOPLE = 20
MAX_BYTES = 1 << 30
MAX_AGE = 30
CLOCK_TOLERANCE = 2
ROUTES = frozenset(("sfu", "turn", "signalling"))
COUNTERS = frozenset(path + "_" + direction for path in ROUTES for direction in ("rx", "tx"))
REQUIRED = frozenset((
    "existing_stockholm_host", "verified_no_charge_plan", "no_paid_services_or_paths",
    "no_billable_cpu_burst", "verified_spare_cpu_memory", "shared_meter_proven",
    "automatic_cutoff_proven", "no_unmetered_fallback", "media_rate_limits_proven",
))
FIELDS = REQUIRED | frozenset((
    "observed_at", "month", "free_until", "free_bytes", "shared_used_bytes", "reserve_bytes",
    "external_grants", "other_active_rooms", "room_limit", "seat_limit", "tested_seats",
    "available_relay_allocations", "tested_relay_peak", "tested_combined_bps", "approved_bytes", "covered_routes",
))
LOAD = frozenset(("seconds", "audio_kbps", "video_kbps", "signalling_kbps", "overhead_percent"))


class Denied(ValueError):
    """No further simulated transfer is permitted."""


def require(condition, message):
    if not condition:
        raise Denied(message)


def integer(n, minimum=0, maximum=2**63 - 1):
    return type(n) is int and minimum <= n <= maximum


def utc_month(second):
    require(integer(second, 0, 253402300799), "Invalid UTC clock")
    return dt.datetime.fromtimestamp(second, dt.timezone.utc).strftime("%Y-%m")


def envelope(load):
    """Everyone publishes at the declared caps, receives all other streams and uses a relay."""
    require(type(load) is dict and load.keys() == LOAD and all(integer(x) for x in load.values()),
            "Missing or invalid traffic assumptions")
    require(min(load["seconds"], load["audio_kbps"], load["video_kbps"], load["signalling_kbps"]) > 0
            and load["overhead_percent"] >= 25, "Full video and signalling caps plus headroom are required")
    media = estimate(people=PEOPLE, remote_videos=PEOPLE-1,
                     **{k: load[k] for k in LOAD if k != "signalling_kbps"})
    # The shared meter sees one SFU leg plus ingress and egress at a single relay.
    # Reserve both directions of the separate signalling path for every participant.
    signal = (2 * PEOPLE * load["signalling_kbps"] * 125 * load["seconds"]
              * (100 + load["overhead_percent"]) + 99) // 100
    total = 3 * media["combined_bytes"] + signal
    return total, (8 * total + load["seconds"] - 1) // load["seconds"]


def observation(sample, now):
    require(type(sample) is dict and sample.keys() == FIELDS, "Incomplete host or allowance evidence")
    require(all(sample[k] is True for k in REQUIRED), "Free operation or coverage is unverified")
    require(all(integer(sample[k]) for k in FIELDS - REQUIRED - {"month", "covered_routes"}),
            "Invalid time, capacity or usage")
    at = sample["observed_at"]
    require(0 <= now - at <= MAX_AGE and type(sample["month"]) is str and
            sample["month"] == utc_month(now) == utc_month(at), "Stale or future usage evidence")
    require(now < sample["free_until"] <= 253402300799, "Free window expired or invalid")
    require(sample["external_grants"] == 0 and sample["other_active_rooms"] == 0, "Other grants or rooms outstanding")
    require(sample["room_limit"] == 1 and sample["seat_limit"] == PEOPLE and
            sample["tested_seats"] >= PEOPLE and
            sample["available_relay_allocations"] >= sample["tested_relay_peak"] >= PEOPLE,
            "Single-room or relay capacity insufficient")
    routes = sample["covered_routes"]
    require(type(routes) is list and all(type(r) is str for r in routes) and
            len(routes) == len(ROUTES) and set(routes) == ROUTES, "Missing or ambiguous traffic coverage")
    # Snapshot all comparisons into an immutable value. Later caller mutation cannot change the baseline.
    fixed = {k: sample[k] for k in FIELDS if k != "observed_at"}
    return at, hashlib.sha256(json.dumps(fixed, sort_keys=True).encode()).hexdigest()


def assess(baseline, current, load, now):
    """A positive result is only an estimate. No budget is issued here."""
    month = utc_month(now)
    first, known = observation(baseline, now)
    latest, observed = observation(current, now)
    require(first < latest and known == observed, "Two distinct, consistent observations are required")
    required, bps = envelope(load)
    cap = current["approved_bytes"]
    require(required <= cap <= MAX_BYTES, "Insufficient or overlarge pilot ceiling")
    require(current["tested_combined_bps"] >= bps, "Combined throughput is unproven")
    require(current["reserve_bytes"] > 0 and
            current["free_bytes"] - current["shared_used_bytes"] - current["reserve_bytes"] >= 2 * cap,
            "Shared allowance cannot cover other uses and twice the pilot ceiling")
    end = now + load["seconds"]
    require(utc_month(end) == month and end < current["free_until"], "Grant crosses an expiry boundary")
    return dict(month=month, ends_at=end, ceiling=cap, projected_bytes=required, required_bps=bps,
                checked_at=latest, observation_hash=known, live_enabled=False)


def private_dir(root):
    descriptor = os.open(root, os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY)
    info = os.fstat(descriptor)
    if info.st_uid != os.geteuid() or info.st_mode & 0o077:
        os.close(descriptor)
        raise Denied("Use a private journal directory owned by the operator")
    return descriptor


class Trial:
    """One local process owns a simulated window. Reopening an old grant is unsupported."""
    def __init__(self, root, baseline, current, load, *, wall=time.time, elapsed=time.monotonic):
        self._owner = os.getpid()
        self._lock = threading.Lock()
        self._closed = True
        self._wall, self._elapsed = wall, elapsed
        self._started = self._last_tick = elapsed()
        self._issued_at = self._last_time = int(wall())
        plan = assess(baseline, current, load, self._last_time)
        self._checked_at = plan["checked_at"]
        self._fingerprint = plan["observation_hash"]
        self._duration = load["seconds"]
        self._month = plan["month"]
        self._deadline = plan["ends_at"]
        self._cap = plan["ceiling"]
        self._total = 0
        self._filename = self._month + ".reserved"
        self._root = Path(root)
        self._receipt = json.dumps(plan, sort_keys=True).encode()
        # Create exactly once per approved UTC month. A crash, aborted write or restart
        # forfeits the entire reservation. No path reopens, resets or tops up a grant.
        try:
            directory = private_dir(self._root)
            try:
                fd = os.open(self._filename, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                             0o600, dir_fd=directory)
                try:
                    require(os.write(fd, self._receipt) == len(self._receipt), "Incomplete receipt")
                    os.fsync(fd)
                    info = os.fstat(fd)
                    self._identity = (info.st_dev, info.st_ino, info.st_ctime_ns)
                finally:
                    os.close(fd)
                os.fsync(directory)
            finally:
                os.close(directory)
            self._verify(current)
        except OSError:
            raise Denied("Journal unavailable or billing month already reserved") from None
        self._closed = False

    def _clock(self):
        now = int(self._wall())
        tick = self._elapsed()
        require(self._last_time <= now < self._deadline and self._last_tick <= tick < self._started + self._duration,
                "Clock rollback or expired grant")
        require(abs((now - self._issued_at) - (tick - self._started)) <= CLOCK_TOLERANCE,
                "Clock changed unexpectedly")
        require(now - self._checked_at <= MAX_AGE, "Monitoring gap")
        return now, tick

    def _verify(self, sample):
        now, tick = self._clock()
        observed, fingerprint = observation(sample, now)
        require(fingerprint == self._fingerprint and observed >= self._checked_at,
                "Shared usage, approval or host state changed")
        directory = private_dir(self._root)
        try:
            fd = os.open(self._filename, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
            try:
                info = os.fstat(fd)
                require((info.st_dev, info.st_ino, info.st_ctime_ns) == self._identity and
                        stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid()
                        and not info.st_mode & 0o077 and info.st_nlink == 1 and
                        os.read(fd, len(self._receipt) + 1) == self._receipt, "Reservation changed")
            finally:
                os.close(fd)
        finally:
            os.close(directory)
        self._last_time, self._last_tick = now, tick
        # A slow storage read must not take a batch past either deadline.
        self._last_time, self._last_tick = self._clock()
        self._checked_at = observed

    def account(self, sample, batch):
        """Validate a proposed batch of six non-negative byte deltas before simulated transfer."""
        require(os.getpid() == self._owner, "Cannot inherit a grant")
        with self._lock:
            require(not self._closed, "Trial closed")
            self._closed = True
            try:
                self._verify(sample)
            except OSError:
                raise Denied("Cannot verify reservation") from None
            require(type(batch) is dict and batch.keys() == COUNTERS, "Incomplete byte coverage")
            values = tuple(batch.values())
            require(all(integer(n) for n in values), "Invalid byte deltas")
            proposed = self._total + sum(values)
            require(proposed <= self._cap, "Combined grant exhausted")
            self._total = proposed
            self._closed = self._total == self._cap
            return self._cap - self._total

    def close(self):
        with self._lock:
            self._closed = True


def _strict_object(items):
    result = dict(items)
    require(len(items) == len(result), "Duplicate evidence field")
    return result


def preview(source, now):
    """Read one bounded JSON request for assessment only. Never return internal proof hashes."""
    raw = source.read(65_537)
    require(len(raw) <= 65_536, "Oversized input")
    data = json.loads(raw, object_pairs_hook=_strict_object)
    require(type(data) is dict and data.keys() == {"baseline", "current", "load"}, "Wrong input sections")
    result = assess(**data, now=now)
    del result["observation_hash"]
    return dict(result, assessment="offline estimate within envelope", reserved=False)


if __name__ == "__main__":
    import sys

    try:
        print(json.dumps(preview(sys.stdin.buffer, int(time.time())), sort_keys=True))
    except (Denied, ValueError, TypeError, OSError, RecursionError, OverflowError) as exc:
        # Never copy raw input or an individual host value into a log.
        message = str(exc) if isinstance(exc, Denied) else "Invalid or unavailable evidence"
        print(json.dumps(dict(assessment="denied", reason=message, reserved=False, live_enabled=False)))
        sys.exit(2)
