#!/usr/bin/env python3
"""Fail-closed byte grants for the dedicated Vellivex TURN network namespace."""
import argparse
import calendar
import contextlib
import datetime as dt
import fcntl
import json
import os
from pathlib import Path
import subprocess
import tempfile

NAMESPACE = "vx-turn"
ADDRESS = "192.0.2.2"
STATE = Path("/var/lib/vellivex-turn-budget")
TABLE = "vx_budget"
PRIVATE_DESTINATIONS = (
    "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
    "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16", "198.18.0.0/15",
    "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
)


def wall_time():
    return dt.datetime.now(dt.timezone.utc)


def ceiling_end(now):
    last = calendar.monthrange(now.year, now.month)[1]
    return dt.datetime(now.year, now.month, last, tzinfo=dt.timezone.utc) + dt.timedelta(days=1)


def initial_rules():
    # Charge before destination NAT and after source NAT so each packet
    # crossing the namespace edge uses the same time-limited allowance.
    denied = ", ".join(PRIVATE_DESTINATIONS)
    return f"""add table inet {TABLE}
add set inet {TABLE} enabled {{ type ipv4_addr; flags timeout; }}
add set inet {TABLE} blocked {{ type ipv4_addr; flags interval; auto-merge; elements = {{ {denied} }}; }}
add chain inet {TABLE} grant
add chain inet {TABLE} input {{ type filter hook prerouting priority -150; policy drop; }}
add rule inet {TABLE} input iifname "lo" accept
add rule inet {TABLE} input limit rate over 1200/second burst 200 packets drop
add rule inet {TABLE} input ip daddr @enabled ct state established,related jump grant
add rule inet {TABLE} input ip daddr @enabled udp dport {{ 3478, 49160-49191 }} jump grant
add rule inet {TABLE} input ip daddr @enabled tcp dport {{ 3478, 5349 }} jump grant
add chain inet {TABLE} forward {{ type filter hook forward priority filter; policy drop; }}
add chain inet {TABLE} output {{ type filter hook postrouting priority 110; policy drop; }}
add rule inet {TABLE} output oifname "lo" accept
add rule inet {TABLE} output ip daddr @blocked drop
add rule inet {TABLE} output ip saddr @enabled jump grant
"""


def nft(script):
    subprocess.run(["ip", "netns", "exec", NAMESPACE, "nft", "-f", "-"],
                   input=script, text=True, check=True)


def closed_rules():
    return f"flush set inet {TABLE} enabled\nflush chain inet {TABLE} grant\n"


def grant_rules(amount, seconds):
    # One counter meters incoming and outgoing traffic together, putting a strict upper
    # bound on egress while stopping delivery to coturn when the same grant expires.
    return closed_rules() + (
        f"add rule inet {TABLE} grant quota until {amount} bytes counter accept\n"
        f"add element inet {TABLE} enabled {{ {ADDRESS} timeout {seconds}s }}\n"
    )


class Budget:
    def __init__(self, directory=STATE, clock=wall_time, apply=nft):
        self.directory = Path(directory)
        self.clock = clock
        self.apply = apply

    @contextlib.contextmanager
    def locked(self):
        self.directory.mkdir(mode=0o700, exist_ok=True)
        info = self.directory.lstat()
        if (not self.directory.is_dir() or self.directory.is_symlink() or info.st_uid != os.geteuid()
                or info.st_mode & 0o077):
            raise ValueError("Use a protected budget directory owned by the service administrator.")
        with (self.directory / "lock").open("a+") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            yield

    def write(self, path, state):
        with tempfile.NamedTemporaryFile(mode="w", dir=self.directory, delete=False) as stream:
            tmp = Path(stream.name)
            try:
                json.dump(state, stream, sort_keys=True)
                stream.flush()
                os.fsync(stream.fileno())
                os.replace(tmp, path)
                fd = os.open(self.directory, os.O_RDONLY | os.O_DIRECTORY)
                try:
                    os.fsync(fd)
                finally:
                    os.close(fd)
            finally:
                tmp.unlink(missing_ok=True)

    def approve(self, month, ceiling, verified_free, reserved_elsewhere, plan_until):
        if reserved_elsewhere < 0 or verified_free < 2 * ceiling + reserved_elsewhere:
            raise ValueError("Reserve other usage and twice the pilot IP-byte ceiling in verified transfer headroom.")
        return self._record_approval(month, ceiling, plan_until)

    def approve_free_plan(self, month, ceiling, account_plan, credit_cents, reserve_cents,
                          max_cents_per_gb, plan_until):
        if account_plan != "free" or not 0 < ceiling <= 1024 ** 3:
            raise ValueError("Credit-backed approval requires a verified no-charge AWS Free plan and at most 1 GiB.")
        if max_cents_per_gb <= 0 or reserve_cents < 0:
            raise ValueError("Supply the current maximum regional internet transfer rate and credit reserve.")
        # Budget twice the aggregate IP-byte cap at the highest published tariff. Use
        # decimal GB and round up to a whole cent, even when free GB may remain.
        required_cents = (2 * ceiling * max_cents_per_gb + 10**9 - 1) // 10**9
        if credit_cents - reserve_cents < required_cents:
            raise ValueError("Available Free plan credits do not cover the bounded transfer and reserve.")
        return self._record_approval(month, ceiling, plan_until)

    def _record_approval(self, month, ceiling, plan_until):
        with self.locked():
            now = self.clock()
            if month != now.strftime("%Y-%m"):
                raise ValueError("Approve only the current verified UTC billing month.")
            if plan_until.tzinfo is None or plan_until <= now:
                raise ValueError("Supply the verified future free-plan expiry including its time zone.")
            if ceiling <= 0:
                raise ValueError("The approved ceiling must be positive.")
            path = self.directory / (month + ".json")
            if path.exists():
                raise ValueError("This month's budget already exists. It cannot be reset or increased.")
            self.write(path, dict(month=month, ceiling=ceiling, issued=0,
                                  ends_at=int(min(plan_until, ceiling_end(now)).timestamp())))
            return ceiling

    def grant(self, amount, lifetime):
        with self.locked():
            now = self.clock()
            month = now.strftime("%Y-%m")
            path = self.directory / (month + ".json")
            if not path.is_file():
                raise ValueError("This UTC month has no verified, approved budget.")
            state = json.loads(path.read_text())
            if (set(state) != {"month", "ceiling", "issued", "ends_at"} or state["month"] != month or
                    type(state["ends_at"]) is not int or
                    type(state["ceiling"]) is not int or type(state["issued"]) is not int or
                    not 0 <= state["issued"] <= state["ceiling"]):
                raise ValueError("Budget journal is invalid. Keep service closed.")
            if not 0 < amount <= state["ceiling"] - state["issued"] or not 1 <= lifetime <= 31 * 86400:
                raise ValueError("Grant exceeds the remaining approval or requested lifetime.")
            ends = min(ceiling_end(now), dt.datetime.fromtimestamp(state["ends_at"], dt.timezone.utc),
                       now + dt.timedelta(seconds=lifetime))
            if ends <= now:
                raise ValueError("The original free-plan approval expired.")
            # Reserve *before* modifying the kernel. No refund on crash, reboot, shutdown or lost reply.
            state["issued"] += amount
            self.write(path, state)
            remaining_seconds = int((ends - self.clock()).total_seconds())
            if remaining_seconds <= 0:
                self.apply(closed_rules())
                raise ValueError("Grant expired during reservation.")
            self.apply(grant_rules(amount, remaining_seconds))
            return state["ceiling"] - state["issued"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("init", help="Create a closed gate in an empty, disconnected namespace.")
    sub.add_parser("close", help="Immediately block all non-loopback egress; forfeit this grant.")
    approve = sub.add_parser("approve", help="Record a non-renewing UTC monthly budget, leaving networking closed.")
    credit = sub.add_parser("approve-free-plan", help="Approve up to 1 GiB on a verified no-charge AWS Free plan.")
    for mode in (approve, credit):
        mode.add_argument("--month", required=True)
        mode.add_argument("--ceiling-bytes", type=int, required=True)
        mode.add_argument("--free-plan-until", type=dt.datetime.fromisoformat, required=True)
    approve.add_argument("--verified-free-bytes", type=int, required=True)
    approve.add_argument("--other-use-reserve-bytes", type=int, required=True)
    credit.add_argument("--verified-account-plan", choices=["free"], required=True)
    credit.add_argument("--available-credit-cents", type=int, required=True)
    credit.add_argument("--other-use-reserve-cents", type=int, required=True)
    credit.add_argument("--maximum-usd-cents-per-gb", type=int, required=True)
    grant = sub.add_parser("grant", help="Replace the current allowance using an irreversible budget reservation.")
    grant.add_argument("--bytes", type=int, required=True)
    grant.add_argument("--seconds", type=int, required=True)
    args = parser.parse_args()
    if os.geteuid() != 0:
        parser.error("The live host budget must be managed by root.")
    budget = Budget()
    if args.cmd == "init":
        # Initialization is only safe before the new namespace has any network links.
        links = subprocess.run(["ip", "-n", NAMESPACE, "-j", "link", "show"],
                               check=True, text=True, capture_output=True)
        if any(link["ifname"] != "lo" or "UP" in link["flags"] for link in json.loads(links.stdout)):
            parser.error("Refusing to initialize a connected namespace.")
        table = subprocess.run(["ip", "netns", "exec", NAMESPACE, "nft", "list", "table", "inet", TABLE],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if table.returncode == 0:
            parser.error("The pilot namespace already has a budget gate.")
        nft(initial_rules())
    elif args.cmd == "close":
        with budget.locked():
            nft(closed_rules())
    elif args.cmd == "approve":
        amount = budget.approve(args.month, args.ceiling_bytes, args.verified_free_bytes,
                                args.other_use_reserve_bytes, args.free_plan_until)
        print(f"Recorded {amount} pilot bytes for this UTC month.")
    elif args.cmd == "approve-free-plan":
        amount = budget.approve_free_plan(args.month, args.ceiling_bytes, args.verified_account_plan,
                                          args.available_credit_cents, args.other_use_reserve_cents,
                                          args.maximum_usd_cents_per_gb, args.free_plan_until)
        print(f"Recorded {amount} pilot bytes for this UTC month under the confirmed Free plan.")
    elif args.cmd == "grant":
        remaining = budget.grant(args.bytes, args.seconds)
        print(f"Applied a bounded grant. {remaining} bytes remain unissued for this UTC month.")


if __name__ == "__main__":
    main()
