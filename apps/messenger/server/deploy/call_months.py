#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Optional, finite UTC month grants for the existing Stockholm TURN and SFU namespaces."""
import argparse
from contextlib import contextmanager
import datetime as dt
import fcntl
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import time

import conference_gate as sfu
import turn_budget as turn
from turn_stage import FIRST_MONTH, stockholm_host, SYSTEM_NAME

UTC = dt.timezone.utc
CAPS = {"relay": 1024**3, "conference": 384 * 1024**2}
GATES = {"relay": (turn.NAMESPACE, turn.TABLE, SYSTEM_NAME),
         "conference": (sfu.NAMESPACE, "vx_sfu", "vellivex-sfu.service")}
MARGIN = 600  # Both gates close by 23:50 UTC on the last day.
PLAN = "call-months-v1.json"


def require(ok):
    if not ok:
        raise ValueError("Invalid or unavailable Stockholm call budget. No new grant allowed.")


def months(first, last):
    require(all(isinstance(x, str) and re.fullmatch(r"[0-9]{4}-(0[1-9]|1[0-2])", x)
                for x in (first, last)) and FIRST_MONTH <= first <= last)
    current = dt.datetime.fromisoformat(first + "-01T00:00:00+00:00")
    result = []
    while current.strftime("%Y-%m") <= last:
        require(len(result) < 12)
        result.append(current.strftime("%Y-%m"))
        current = turn.ceiling_end(current)
    return result, int(current.timestamp())


def run(*args, script=None):
    # nft interprets absolute times in the caller's time zone.
    return subprocess.run(args, check=True, text=True, capture_output=True, input=script, timeout=5,
                          env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "TZ": "UTC"}).stdout


def clock():
    require(run("timedatectl", "show", "--property=NTPSynchronized", "--value").strip() == "yes")
    return {"utc": int(time.time()), "boot": Path("/proc/sys/kernel/random/boot_id").read_text().strip(),
            "elapsed": int(time.clock_gettime(time.CLOCK_BOOTTIME))}


def check_clock(before, now):
    for sample in (before, now):
        require(type(sample) is dict and set(sample) == {"utc", "boot", "elapsed"} and
                type(sample["utc"]) is int and sample["utc"] > 0 and
                type(sample["elapsed"]) is int and sample["elapsed"] >= 0 and
                isinstance(sample["boot"], str) and re.fullmatch("[a-f0-9-]{36}", sample["boot"]))
    wall = now["utc"] - before["utc"]
    require(wall >= 0)
    if before["boot"] == now["boot"]:
        elapsed = now["elapsed"] - before["elapsed"]
        require(elapsed >= 0 and abs(wall - elapsed) <= 30)


def rules(target, amount, now, end):
    """One quota for both directions. Neither a time jump nor a stalled timer extends the grant."""
    require(target in CAPS and type(amount) is int and 0 < amount <= CAPS[target])
    current = dt.datetime.fromtimestamp(now, UTC)
    require(type(now) is int and type(end) is int and now < end <= int(turn.ceiling_end(current).timestamp()))
    _, table, _ = GATES[target]
    close = turn.closed_rules() if target == "relay" else sfu.close_rules()
    addresses = [turn.ADDRESS] if target == "relay" else [sfu.LOCAL, "127.0.0.1"]
    enabled = ", ".join(f"{addr} timeout {end - now}s" for addr in addresses)
    start = current.strftime("%Y-%m-%d %H:%M:%S")
    stop = dt.datetime.fromtimestamp(end, UTC).strftime("%Y-%m-%d %H:%M:%S")
    return (close + f'add rule inet {table} grant meta time >= "{start}" meta time < "{stop}" '
            f"quota until {amount} bytes counter accept\n"
            f"add rule inet {table} grant drop\n"
            f"add element inet {table} enabled {{ {enabled} }}\n")


def read(path):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, "r") as stream:
        info = os.fstat(fd)
        require(stat.S_ISREG(info.st_mode) and info.st_uid == os.geteuid() and info.st_nlink == 1 and
                not info.st_mode & 0o077 and 0 < info.st_size <= 8192)
        return json.load(stream)


def reserve(path, data):
    # Do not replace reservations, including partial writes after a crash.
    fd = os.open(path, os.O_WRONLY | os.O_NOFOLLOW | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "w") as stream:
        json.dump(data, stream, sort_keys=True)
        stream.flush()
        os.fsync(fd)
    fd = os.open(path.parent, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def inspect_gate(target):
    namespace, table, unit = GATES[target]
    relay = read(Path("/run/vellivex-turn-network.json"))
    stockholm_host(relay["public"])
    require(relay["tls"] is False)
    inode = Path("/run/netns", namespace).stat().st_ino
    if target == "conference":
        conference = read(Path("/run/vellivex-sfu-network.json"))
        require(conference["inode"] == inode and all(conference[k] == relay[k] for k in ("private", "uplink")))
    pid = int(run("systemctl", "show", "--property=MainPID", "--value", unit))
    require(pid > 1 and Path("/proc", str(pid), "ns/net").stat().st_ino == inode)
    entries = json.loads(run("ip", "netns", "exec", namespace, "nft", "-j",
                             "list", "table", "inet", table))["nftables"]
    check_gate(target, entries)


def check_gate(target, entries):
    # Do not overwrite a live timed set, an unrecognised table or missing default-deny hooks.
    table = GATES[target][1]
    sets = [e["set"] for e in entries if e.get("set", {}).get("name") == "enabled"]
    require(len(sets) == 1 and sets[0]["table"] == table and sets[0]["type"] == "ipv4_addr" and
            "timeout" in sets[0]["flags"] and not sets[0].get("elem") and
            not any(e.get("element", {}).get("name") == "enabled" for e in entries))
    hooks = ({"input": "prerouting", "output": "postrouting", "forward": "forward"} if target == "relay"
             else {"in_guard": "input", "out_guard": "output", "no_forward": "forward"})
    chains = {e["chain"]["name"]: e["chain"] for e in entries if "chain" in e}
    require(set(chains) == {*hooks, "grant"} and all(chains[k]["policy"] == "drop" and
            chains[k]["hook"] == hook and chains[k]["type"] == "filter" for k, hook in hooks.items()))
    # Every jump to the quota must be gated by the expiring set.
    jumps = {}
    for item in entries:
        if "rule" not in item:
            continue
        rule = item["rule"]
        name = rule["chain"]
        if name == "grant":  # Atomically replaced in the next transaction.
            continue
        for i, expr in enumerate(rule["expr"]):
            prior = [p["match"] for p in rule["expr"][:i] if "match" in p]
            if "accept" in expr:
                # The only direct accept is for loopback. Conference TCP is metered at output.
                key = {"input": "iifname", "output": "oifname", "in_guard": "iifname"}.get(name)
                require(key and any(m.get("left") == {"meta": {"key": key}} and m.get("op") == "==" and
                                    m.get("right") == "lo" for m in prior))
            elif "jump" in expr:
                require(expr["jump"]["target"] == "grant" and any(m.get("right") == "@enabled" for m in prior))
                jumps[name] = jumps.get(name, 0) + 1
            elif "goto" in expr or "queue" in expr or "vmap" in expr:
                raise ValueError("Unexpected namespace verdict.")
    require(jumps == ({"input": 3, "output": 1} if target == "relay" else {"in_guard": 1, "out_guard": 3}))


def apply(target, script, *, check):
    namespace = GATES[target][0]
    opts = ["--check"] if check else []
    run("ip", "netns", "exec", namespace, "nft", *opts, "-f", "-", script=script)


def validate(plan):
    require(type(plan) is dict and set(plan) == {"first", "last", "caps", "deadline", "approved"})
    periods, end = months(plan["first"], plan["last"])
    require(type(plan["deadline"]) is int and end <= plan["deadline"])
    check_clock(plan["approved"], plan["approved"])
    require(plan["approved"]["utc"] < end - MARGIN)
    caps = plan["caps"]
    require(type(caps) is dict and set(caps) == set(CAPS) and
            all(type(value) is int and 0 < value <= CAPS[key] for key, value in caps.items()))
    return periods


class Calendar:
    """Never derive remaining allowance from counters, a service restart or an absent journal."""
    def __init__(self, relay=turn.STATE, conference=sfu.JOURNAL, *, sample=clock,
                 inspect=inspect_gate, install=apply):
        self.relay, self.conference = Path(relay), Path(conference)
        self.sample, self.inspect, self.install = sample, inspect, install

    @contextmanager
    def locked(self):
        for path in (self.relay, self.conference):
            info = path.lstat()
            require(stat.S_ISDIR(info.st_mode) and info.st_uid == os.geteuid() and not info.st_mode & 0o077)
        # Same lock as legacy TURN approval and grant. Never queue indefinitely behind an outage.
        fd = os.open(self.relay / "lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_NONBLOCK, 0o600)
        with os.fdopen(fd, "r+") as lock:
            require(stat.S_ISREG(os.fstat(fd).st_mode))
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            yield

    def journals(self, month):
        # Occupy the legacy names too. A legacy TURN grant rejects the new schema.
        return self.relay / (month + ".json"), self.conference / ("stockholm-" + month + ".used")

    def approve(self, *, public, first, last, relay_bytes, conference_bytes, free_plan_until,
                verified_account_plan, available_credit_cents, other_use_reserve_cents, maximum_usd_cents_per_gb):
        stockholm_host(public)
        require(verified_account_plan == "free" and isinstance(free_plan_until, dt.datetime) and
                free_plan_until.utcoffset() is not None)
        with self.locked():
            now = self.sample()
            plan = dict(first=first, last=last, approved=now, deadline=int(free_plan_until.timestamp()),
                        caps=dict(relay=relay_bytes, conference=conference_bytes))
            periods = validate(plan)
            require(first >= dt.datetime.fromtimestamp(now["utc"], UTC).strftime("%Y-%m"))
            require(all(type(n) is int and n > 0 for n in
                        (available_credit_cents, other_use_reserve_cents, maximum_usd_cents_per_gb)))
            # Reserve both directions at twice the combined cap for every requested month.
            required = (2 * sum(plan["caps"].values()) * len(periods) * maximum_usd_cents_per_gb + 10**9 - 1) // 10**9
            require(available_credit_cents - other_use_reserve_cents >= required)
            for directory in (self.relay, self.conference):
                path = directory / PLAN
                if path.exists():
                    previous = read(path)
                    validate(previous)
                    require(previous["last"] < dt.datetime.fromtimestamp(now["utc"], UTC).strftime("%Y-%m"))
            for month in periods:
                for path in self.journals(month):
                    require(not path.exists() and not path.is_symlink())
            for month in periods:
                for path in self.journals(month):
                    reserve(path, {"month": month, "plan": plan, "issued": {}})
            # Commit only after *all* monthly reservations exist. A split commit cannot run.
            for directory in (self.relay, self.conference):
                turn.Budget(directory).write(directory / PLAN, plan)
            return required

    def current(self):
        plan = read(self.relay / PLAN)
        periods = validate(plan)
        require(read(self.conference / PLAN) == plan)
        latest = plan["approved"]
        records = {}
        for month in periods:
            relay, conference = self.journals(month)
            record = read(relay)
            require(type(record) is dict and set(record) == {"month", "plan", "issued"} and
                    record["month"] == month and record["plan"] == plan and read(conference) == record)
            issued = record["issued"]
            require(type(issued) is dict and issued.keys() <= CAPS.keys())
            for at in issued.values():
                check_clock(plan["approved"], at)
                require(month == dt.datetime.fromtimestamp(at["utc"], UTC).strftime("%Y-%m"))
                if at["utc"] >= latest["utc"]:
                    latest = at
            records[month] = record
        now = self.sample()
        check_clock(latest, now)
        utc = dt.datetime.fromtimestamp(now["utc"], UTC)
        end = min(int(turn.ceiling_end(utc).timestamp()), plan["deadline"]) - MARGIN
        return records.get(utc.strftime("%Y-%m")), now, end

    def issue(self, target):
        require(target in CAPS)
        with self.locked():
            record, now, end = self.current()
            if not record or now["utc"] >= end or target in record["issued"]:
                return False
            self.inspect(target)
            amount = record["plan"]["caps"][target]
            self.install(target, rules(target, amount, now["utc"], end), check=True)
            debit = self.sample()
            check_clock(now, debit)
            require(debit["boot"] == now["boot"] and debit["utc"] < end)
            # A missing journal or a crash between mirrored writes blocks both grants.
            record["issued"][target] = debit
            for path in self.journals(record["month"]):
                turn.Budget(path.parent).write(path, record)
            # No refund on an ambiguous reply, crash, clock change, power loss or namespace replacement.
            current = self.sample()
            check_clock(debit, current)
            require(current["boot"] == debit["boot"] and current["utc"] < end)
            self.install(target, rules(target, amount, current["utc"], end), check=False)
            return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    approve = commands.add_parser("approve", help="Reserve fully covered future months. Does not activate networking.")
    for field in ("public", "first", "last", "verified-account-plan"):
        approve.add_argument("--" + field, required=True)
    for field in ("relay-bytes", "conference-bytes", "available-credit-cents", "other-use-reserve-cents",
                  "maximum-usd-cents-per-gb"):
        approve.add_argument("--" + field, type=int, required=True)
    approve.add_argument("--free-plan-until", type=dt.datetime.fromisoformat, required=True)
    issue = commands.add_parser("issue", help="Spend this UTC month's approved grant once on a closed gate.")
    issue.add_argument("target", choices=[*CAPS, "both"])
    args = vars(parser.parse_args())
    if os.geteuid() != 0:
        parser.error("Requires the service administrator.")
    os.umask(0o077)
    try:
        budget = Calendar()
        if args.pop("command") == "approve":
            print(f"Reserved {budget.approve(**args)} cents across the requested months. No grants issued.")
            return
    except (OSError, ValueError, TypeError, KeyError, OverflowError, subprocess.SubprocessError):
        parser.error("Approval failed. Keep both gates closed and inspect the journals privately.")
    failed = []
    for target in (CAPS if args["target"] == "both" else [args["target"]]):
        try:
            print(target, "grant issued." if budget.issue(target) else "has no new grant due.")
        except (OSError, ValueError, TypeError, KeyError, OverflowError, subprocess.SubprocessError):
            failed.append(target)
    if failed:
        parser.error("Check the " + " and ".join(failed) + " journals privately. Never repeat a debited grant.")


if __name__ == "__main__":
    main()
