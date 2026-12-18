#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Synthetic GitHub runner lab. No host namespace names, service settings or live interfaces."""
import contextlib
import json
import os
import platform
import socket
import subprocess
import sys
import time
import tempfile
import unittest
from pathlib import Path

# The workflow verifies the complete source file list and file hashes before execution.
if sys.flags.isolated:
    sys.path.append(str(Path(__file__).resolve().parent))
from budget_fixture import FixtureWindow, TEST_MAX, guard, synthetic_usage, evidence, START, batch


SERVER, PEER = "192.0.2.1", "192.0.2.2"
PORTS = (13478, 17801, 18443)  # mock TURN, SFU and signalling
ROUTES = dict(zip(("turn", "sfu", "signalling"), PORTS, strict=True))
TABLE = "vx28lab"
TAGS = {f"{k}_{proto}": k for k in guard.COUNTERS for proto in ("udp", "tcp")}


def run(*args, data=None):
    return subprocess.run(args, input=data, text=True,
                          stdout=subprocess.PIPE, check=True, timeout=5).stdout


def check(condition, why):
    if not condition:
        raise RuntimeError(why)


def net_id():
    return os.stat("/proc/self/ns/net").st_ino


def isolated(devices):
    names = {x["ifname"] for x in json.loads(run("ip", "-j", "link"))}
    check(names == set(devices), "Unexpected interface")
    for family in ("-4", "-6"):
        check(not run("ip", family, "route", "show", "default").strip(), "Unexpected uplink")


@contextlib.contextmanager
def pair():
    # Two fresh anonymous namespaces inside the workflow's already empty outer namespace.
    # Their lifetime is bound to process descriptors. No persistent names or host mounts.
    isolated(["lo"])
    with open("/proc/self/ns/net", "rb", buffering=0) as outer:
        os.unshare(os.CLONE_NEWNET)
        isolated(["lo"])
        server_id = net_id()
        check(server_id != os.fstat(outer.fileno()).st_ino, "Namespace creation failed")
        holder = "import os,sys;os.unshare(os.CLONE_NEWNET);print('ready',flush=True);sys.stdin.read()"
        with subprocess.Popen([sys.executable, "-I", "-c", holder], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, text=True) as child:
            try:
                check(child.stdout.readline().strip() == "ready", "No synthetic peer")
                with open(f"/proc/{child.pid}/ns/net", "rb", buffering=0) as peer, \
                     open("/proc/self/ns/net", "rb", buffering=0) as server:
                    check(os.fstat(peer.fileno()).st_ino not in
                          (server_id, os.fstat(outer.fileno()).st_ino), "Peer isolation failed")
                    run("ip", "link", "add", "vxlab0", "type", "veth", "peer", "name", "vxlab1")
                    run("ip", "link", "set", "vxlab1", "netns", str(child.pid))
                    for fd, dev, addr in ((peer, "vxlab1", PEER), (server, "vxlab0", SERVER)):
                        os.setns(fd.fileno(), os.CLONE_NEWNET)
                        isolated(["lo", dev])
                        run("ip", "addr", "add", addr + "/30", "dev", dev)
                        run("ip", "link", "set", dev, "up")
                        isolated(["lo", dev])
                    yield server, peer, server_id
            finally:
                child.stdin.close()
                os.setns(outer.fileno(), os.CLONE_NEWNET)


def exchange(sender, receiver, expected, payload=b"vx", address=None):
    try:
        if address:
            sender.sendto(payload, address)
        else:
            sender.sendall(payload)
    except PermissionError:
        check(not expected, "Unexpected output refusal")
    try:
        result = receiver.recv(len(payload) + 1)
    except TimeoutError:
        check(not expected, "Expected traffic failed")
    else:
        check(expected and result == payload, "Unexpected delivery or corrupt payload")


def closed_rules():
    lines = [f"add table inet {TABLE}",
             f"add set inet {TABLE} vxlab_gate {{ type ipv4_addr; flags timeout; }}"]
    for hook in ("input", "output", "forward"):
        lines.append(f"add chain inet {TABLE} {hook} {{ type filter hook {hook} priority filter; policy drop; }}")
    return "\n".join(lines) + "\n"


def grant_rules(limit, seconds):
    check(guard.integer(limit, 1, TEST_MAX) and guard.integer(seconds, 1, 8), "Unsafe synthetic grant")
    # All six directions enter one anonymous quota object. The per-protocol counters come
    # after the quota so drops and overshoot never count as accepted IP bytes.
    lines = [f"add chain inet {TABLE} vxlab_pool", f"add chain inet {TABLE} vxlab_paid",
             f"add rule inet {TABLE} vxlab_pool quota until {limit} bytes counter jump vxlab_paid"]
    ports = ", ".join(map(str, PORTS))
    for hook, flow, address, field in (("input", "rx", "daddr", "dport"),
                                      ("output", "tx", "saddr", "sport")):
        for proto in ("tcp", "udp"):
            lines.append(f"add rule inet {TABLE} {hook} ip {address} @vxlab_gate "
                         f"{proto} {field} {{ {ports} }} jump vxlab_pool")
            for route, port in ROUTES.items():
                lines.append(f'add rule inet {TABLE} vxlab_paid ip {address} {SERVER} {proto} {field} {port} '
                             f'counter accept comment "{route}_{flow}_{proto}"')
    lines.append(f"add element inet {TABLE} vxlab_gate {{ {SERVER} timeout {seconds}s }}")
    return "\n".join(lines) + "\n"


def parse(rows, limit):
    """Require exactly one pooled counter and all twelve classified counters, even zeroes."""
    values, pooled = {}, []
    for item in rows:
        rule = item.get("rule", {})
        usage = [e["counter"]["bytes"] for e in rule.get("expr", []) if "counter" in e]
        if not usage:
            continue
        guard.require(len(usage) == 1 and guard.integer(usage[0], 0, limit), "Unexpected counter")
        if rule["chain"] == "vxlab_pool":
            pooled.append(usage[0])
        else:
            tag = rule.get("comment")
            guard.require(rule["chain"] == "vxlab_paid" and tag in TAGS and tag not in values,
                          "Duplicate or unclassified counter")
            values[tag] = usage[0]
    guard.require(values.keys() == TAGS.keys() and pooled == [sum(values.values())],
                  "Incomplete or inconsistent kernel ledger")
    return {k: values[k + "_udp"] + values[k + "_tcp"] for k in guard.COUNTERS}


def expect_closed(operation):
    try:
        operation()
    except guard.Denied:
        return
    raise AssertionError("An invalid or closed reservation reopened")


def scenario(case, tail):
    with pair() as (server, peer, identity), contextlib.ExitStack() as sockets, tempfile.TemporaryDirectory() as root:
        def nft(*args, data=None):
            check(net_id() == identity, "Wrong test namespace")
            isolated(["lo", "vxlab0"])
            return run("nft", *args, data=data)

        def arm(limit, ttl):
            nft("-f", "-", data=grant_rules(limit, ttl))

        def disarm():
            nft("flush", "set", "inet", TABLE, "vxlab_gate")

        def read():
            return parse(json.loads(nft("-j", "list", "table", "inet", TABLE))["nftables"], tail)

        def endpoint(kind, port=0):
            os.setns((server if port else peer).fileno(), os.CLONE_NEWNET)
            try:
                sock = sockets.enter_context(socket.socket(socket.AF_INET, kind))
                sock.settimeout(.2)
                sock.bind((SERVER if port else PEER, port))
                return sock
            finally:
                os.setns(server.fileno(), os.CLONE_NEWNET)

        def reconnect_denied(port):
            with endpoint(socket.SOCK_STREAM) as client:
                try:
                    client.connect((SERVER, port))
                except TimeoutError:
                    return
                raise AssertionError("New TCP connection bypassed the gate")

        nft("-f", "-", data=closed_rules())
        udp = {name: (endpoint(socket.SOCK_DGRAM, port), endpoint(socket.SOCK_DGRAM))
               for name, port in ROUTES.items()}
        listeners = {name: endpoint(socket.SOCK_STREAM, port) for name, port in ROUTES.items()}
        for listener in listeners.values():
            listener.listen()
        local, remote = udp["turn"]
        exchange(remote, local, False, address=local.getsockname())
        exchange(local, remote, False, address=remote.getsockname())
        reconnect_denied(PORTS[0])
        sample = evidence(START)
        used = synthetic_usage(sample, tail)
        window = FixtureWindow(root, arm, disarm)
        sockets.callback(window.close)
        if case == "refused":
            expect_closed(lambda: window.start(dict(sample, verified_no_charge_plan=False), used))
            check("vxlab_pool" not in nft("list", "table", "inet", TABLE), "Unexpected kernel grant")
            for name, (local, remote) in udp.items():
                exchange(local, remote, False, address=remote.getsockname())
                exchange(remote, local, False, address=local.getsockname())
                reconnect_denied(ROUTES[name])
            print("Passed refused admission, zero bytes delivered")
            return

        ttl = 4 if case == "expiry" else 8
        started = time.monotonic()
        check(window.start(sample, used, ttl) == tail, "Wrong reservation balance")
        check(sum(read().values()) == 0, "Budget spent before grant")
        outside = endpoint(socket.SOCK_DGRAM, 19999)
        exchange(remote, outside, False, address=outside.getsockname())
        exchange(outside, remote, False, address=remote.getsockname())
        check(sum(read().values()) == 0, "Unexpected service was metered")
        for name, (local, remote) in udp.items():
            for flow, a, b in (("tx", local, remote), ("rx", remote, local)):
                before = read()
                exchange(a, b, True, address=b.getsockname())
                before[name + "_" + flow] += 30
                check(read() == before, "Misclassified UDP/IP bytes")
        check(window.step(sample, read) == tail - 180, "UDP debit mismatch")
        tcp = {}
        for name, listener in listeners.items():
            client = endpoint(socket.SOCK_STREAM)
            client.connect(listener.getsockname())
            conn = sockets.enter_context(listener.accept()[0])
            conn.settimeout(.2)
            tcp[name] = (conn, client)
            exchange(conn, client, True)
            exchange(client, conn, True)
        time.sleep(.15)  # allow delayed TCP acknowledgements to settle before reconciliation
        balanced = read()
        check(all(value > 32 for value in balanced.values()), "A TCP direction avoided the meter")
        check(window.step(sample, lambda: balanced) == tail - sum(balanced.values()), "TCP debit mismatch")
        check(sum(balanced.values()) < tail // 2 and time.monotonic() - started < ttl, "Fixture not live")

        if case == "expiry":
            # No close callback, heartbeat, further sample or refresh until after the blocked probes.
            time.sleep(ttl + .4)
            check(0 < sum(read().values()) < tail // 2, "Expiry confused with exhaustion")
        elif case in guard.COUNTERS:
            route, direction = case.split("_")
            local, remote = udp[route]
            sender, receiver = (local, remote) if direction == "tx" else (remote, local)
            for _ in range(32):
                try:
                    sender.sendto(b"B" * 1024, receiver.getsockname())
                except PermissionError:
                    check(direction == "tx", "Unexpected peer refusal")
            delivered = 0
            while True:
                try:
                    check(receiver.recv(2048) == b"B" * 1024, "Damaged datagram")
                    delivered += 1
                except TimeoutError:
                    break
            after = read()
            check(delivered > 0 and after[case] - balanced[case] >= delivered * 1052, "Exhaustion path mismatch")
            check(tail - 1052 <= sum(after.values()) <= tail, "Incorrect kernel ceiling")
            check(window.step(sample, lambda: after) == tail - sum(after.values()), "Exhaustion debit mismatch")
            # The quota is already spent. No disarm call or user-space control is needed.
        else:
            altered, meters = dict(sample), read
            if case == "shared_usage":
                altered["shared_used_bytes"] += 1
            elif case == "route_gap":
                altered["covered_routes"] = ["turn", "sfu"]
            elif case == "meter_gap":
                meters = lambda: {k: v for k, v in read().items() if k != "turn_tx"}
            elif case == "journal":
                next(Path(root).glob("*.reserved")).write_text("synthetic change")
            else:
                raise AssertionError("Unknown synthetic case")
            expect_closed(lambda: window.step(altered, meters))
            expect_closed(lambda: window.step(sample, read))
            expect_closed(lambda: FixtureWindow(root, arm, disarm).start(sample, used))
            check(sum(read().values()) < tail // 2, "Revocation confused with exhaustion")

        final = sum(read().values())
        for name, (local, remote) in udp.items():
            exchange(local, remote, False, address=remote.getsockname())
            exchange(remote, local, False, address=local.getsockname())
            conn, client = tcp[name]
            exchange(client, conn, False)
            exchange(conn, client, False)
            reconnect_denied(ROUTES[name])
        if case != "expiry":
            check(time.monotonic() - started < ttl, "Expiry might have masked a failure")
        check(sum(read().values()) == final, "Traffic resumed after closure or overshoot")
        print("Passed", case, final, "accepted IP bytes of", tail,
              "across six directions, established UDP/TCP and new TCP blocked", flush=True)


class ReservationTests(unittest.TestCase):
    """Pure tests. Only the hosted main function can run the namespace scenarios."""

    def setUp(self):
        self.journal = tempfile.TemporaryDirectory()
        self.addCleanup(self.journal.cleanup)
        self.sample = evidence(START)
        self.tick = 100.0
        self.changes = []
        self.window = self.fresh()

    def fresh(self):
        return FixtureWindow(self.journal.name,
                             lambda cap, ttl: self.changes.append(("grant", cap, ttl)),
                             lambda: self.changes.append(("closed",)), elapsed=lambda: self.tick)

    def test_remaining_balance_is_the_only_kernel_grant(self):
        used = synthetic_usage(self.sample, 11_337)
        self.assertEqual(self.window.start(self.sample, used), 11_337)
        self.assertEqual(self.changes, [("grant", 11_337, 8)])
        self.assertEqual(sum(used.values()) + 11_337, self.sample["approved_bytes"])
        with self.assertRaises(guard.Denied):
            self.fresh().start(self.sample, used)
        self.assertEqual(len(self.changes), 1)
        counters = batch(turn_rx=300, signalling_tx=2)
        self.assertEqual(self.window.step(self.sample, lambda: counters), 11_035)
        self.assertEqual(self.window.step(self.sample, lambda: counters), 11_035)
        counters["sfu_tx"] = 11_035
        self.assertEqual(self.window.step(self.sample, lambda: counters), 0)
        self.assertEqual(self.changes[-1], ("closed",))
        with self.assertRaises(guard.Denied):
            self.window.step(self.sample, batch)
        with self.assertRaises(guard.Denied):
            self.window.start(self.sample, used)

    def test_no_grant_on_unverified_host_or_predebit_gap(self):
        for name, sample, usage in [
            ("unverified", dict(self.sample, shared_meter_proven=False), batch()),
            ("missing", self.sample, {"turn_rx": 0}),
            ("too_large", self.sample, batch()),
            ("empty", self.sample, batch(sfu_tx=self.sample["approved_bytes"])),
            ("negative", self.sample, batch(turn_rx=-1)),
        ]:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as root:
                window = FixtureWindow(root, lambda *v: self.fail("Unexpected grant"), lambda: None)
                with self.assertRaises(guard.Denied):
                    window.start(sample, usage)

    def test_all_six_exhaustion_and_reset_directions(self):
        for key in sorted(guard.COUNTERS):
            for bad in (-1, 0, 4001, None, 2.0, True):
                with self.subTest(key=key, bad=bad), tempfile.TemporaryDirectory() as root:
                    closed = []
                    window = FixtureWindow(root, lambda *_: None, lambda: closed.append(True))
                    window.start(self.sample, synthetic_usage(self.sample, 4000))
                    self.assertEqual(window.step(self.sample, lambda: batch(**{key: 1})), 3999)
                    with self.assertRaises(guard.Denied):
                        window.step(self.sample, lambda: batch(**{key: bad}))
                    with self.assertRaises(guard.Denied):
                        window.step(self.sample, lambda: batch(**{key: 2}))
                    self.assertEqual(closed, [True])

    def test_revocation_and_slow_meter_close_permanently(self):
        def slow():
            self.tick += 10
            return batch()
        for name, sample, meter in [
            ("slow", self.sample, slow),
            ("shared", dict(self.sample, shared_used_bytes=1), batch),
            ("grants", dict(self.sample, external_grants=1), batch),
            ("route", dict(self.sample, covered_routes=["sfu", "turn"]), batch),
            ("stale", dict(self.sample, observed_at=START-31), batch),
            ("missing", self.sample, lambda: {"turn_rx": 0}),
        ]:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as root:
                closed = []
                window = FixtureWindow(root, lambda *_: None, lambda: closed.append(True), elapsed=lambda: self.tick)
                window.start(self.sample, synthetic_usage(self.sample, 12_500))
                with self.assertRaises(guard.Denied):
                    window.step(sample, meter)
                with self.assertRaises(guard.Denied):
                    window.step(self.sample, batch)
                self.assertEqual(closed, [True])

    def test_short_kernel_deadline_wins_even_if_observation_changes_during_read(self):
        def delayed():
            self.tick += 4
            return batch()
        self.window.start(self.sample, synthetic_usage(self.sample, 8_000), ttl=4)
        with self.assertRaises(guard.Denied):
            self.window.step(self.sample, delayed)
        self.assertEqual(self.changes, [("grant", 8_000, 4), ("closed",)])
        with self.assertRaises(guard.Denied):
            self.window.step(self.sample, batch)

    def test_kernel_read_or_arm_failure_is_terminal(self):
        def error(*args):
            raise OSError("synthetic")
        used = synthetic_usage(self.sample, TEST_MAX)
        self.window.start(self.sample, used)
        with self.assertRaises(OSError):
            self.window.step(self.sample, error)
        self.assertEqual(self.changes[-1], ("closed",))
        with self.assertRaises(guard.Denied):
            self.fresh().start(self.sample, used)
        with tempfile.TemporaryDirectory() as root:
            closed = []
            window = FixtureWindow(root, error, lambda: closed.append(True))
            with self.assertRaises(OSError):
                window.start(self.sample, used)
            self.assertEqual(closed, [True])

    def test_every_counter_is_known_exactly_once_and_reconciled(self):
        def row(chain, count, tag=""):
            return {"rule": {"chain": chain, "expr": [{"counter": {"bytes": count}}], "comment": tag}}
        rows = [row("vxlab_paid", i, tag) for i, tag in enumerate(sorted(TAGS), 1)]
        pooled = row("vxlab_pool", 78)
        combined = parse(rows+[pooled], TEST_MAX)
        self.assertEqual(sum(combined.values()), 78)
        self.assertEqual(combined.keys(), guard.COUNTERS)
        for variant in [rows, rows+[pooled, pooled], rows+[row("vxlab_pool", 77)],
                        rows[:-1]+[pooled], rows+[pooled, rows[0]], rows+[pooled, row("other", 0)]]:
            with self.assertRaises(guard.Denied):
                parse(variant, TEST_MAX)
        with self.assertRaises(guard.Denied):
            parse(rows+[pooled], 77)

    def test_default_drop_single_meter_single_nonrenewing_grant(self):
        self.assertEqual(closed_rules().count("policy drop"), 3)
        self.assertNotIn("accept", closed_rules())
        rules = grant_rules(12_345, 4)
        self.assertEqual(rules.count("quota until 12345 bytes"), 1)
        self.assertEqual(rules.count("jump vxlab_pool"), 4)
        self.assertEqual(rules.count("timeout 4s"), 1)
        self.assertEqual(rules.count("add element"), 1)
        self.assertEqual(rules.count("counter accept"), len(TAGS))
        for tag in TAGS:
            self.assertEqual(rules.count(f'comment "{tag}"'), 1)
        for limit, seconds in [(0, 4), (TEST_MAX+1, 4), (1, 0), (1, 9), (True, 2)]:
            with self.assertRaises(RuntimeError):
                grant_rules(limit, seconds)


def main():
    check(len(sys.argv) == 1 and os.geteuid() == 0 and sys.flags.isolated, "Restricted QA invocation")
    check(os.environ.get("VX_LAB") == "Vellivex/v-security-suite:qa/messenger-alpha28-budget:github-hosted",
          "Disposable GitHub runner only")
    release = platform.freedesktop_os_release()
    check(release["ID"] == "ubuntu" and release["VERSION_ID"] == "24.04", "Wrong lab image")
    check(net_id() != os.stat("/proc/1/ns/net").st_ino, "Outer network namespace missing")
    for i, case in enumerate(("refused", *sorted(guard.COUNTERS), "shared_usage", "route_gap",
                              "meter_gap", "journal", "expiry")):
        scenario(case, TEST_MAX - i * 257)
    print("All 12 synthetic namespace scenarios passed. No live allowance or service was enabled.")


if __name__ == "__main__":
    main()
