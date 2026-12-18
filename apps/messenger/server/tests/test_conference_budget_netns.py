#!/usr/bin/env python3
"""Synthetic GitHub runner lab. No host namespace names, service settings or live interfaces."""
import contextlib
import json
import os
import platform
import socket
import subprocess
import sys
import time


SERVER, PEER = "192.0.2.1", "192.0.2.2"
PORTS = (13478, 17801, 18443)  # mock TURN, SFU and signalling
LIMIT = 16384
TABLE = "vx27lab"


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


def rules():
    ports = ", ".join(map(str, PORTS))
    script = [
        f"add table inet {TABLE}",
        f"add set inet {TABLE} vxlab_gate {{ type ipv4_addr; flags timeout; }}",
        f"add chain inet {TABLE} vxlab_pool",
        f"add rule inet {TABLE} vxlab_pool quota until {LIMIT} bytes counter accept",
        f"add chain inet {TABLE} forward {{ type filter hook forward priority filter; policy drop; }}",
    ]
    for hook, direction, port in (("input", "daddr", "dport"), ("output", "saddr", "sport")):
        script.append(f"add chain inet {TABLE} {hook} {{ type filter hook {hook} priority filter; policy drop; }}")
        for proto in ("udp", "tcp"):
            script.append(f"add rule inet {TABLE} {hook} ip {direction} @vxlab_gate "
                          f"{proto} {port} {{ {ports} }} jump vxlab_pool")
    return "\n".join(script) + "\n"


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


def scenario(expiry):
    with pair() as (server, peer, identity), contextlib.ExitStack() as sockets:
        def nft(*args, data=None):
            check(net_id() == identity, "Wrong test namespace")
            isolated(["lo", "vxlab0"])
            return run("nft", *args, data=data)

        def accepted():
            rows = json.loads(nft("-j", "list", "chain", "inet", TABLE, "vxlab_pool"))["nftables"]
            counts = [e["counter"]["bytes"] for row in rows
                      for e in row.get("rule", {}).get("expr", []) if "counter" in e]
            check(len(counts) == 1 and 0 <= counts[0] <= LIMIT, "Shared counter missing or excessive")
            return counts[0]

        def endpoint(kind, port=0):
            os.setns((server if port else peer).fileno(), os.CLONE_NEWNET)
            try:
                sock = sockets.enter_context(socket.socket(socket.AF_INET, kind))
                sock.settimeout(.25)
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

        nft("-f", "-", data=rules())
        udp = [(endpoint(socket.SOCK_DGRAM, port), endpoint(socket.SOCK_DGRAM)) for port in PORTS]
        listeners = [endpoint(socket.SOCK_STREAM, port) for port in PORTS]
        for listener in listeners:
            listener.listen()
        local, remote = udp[0]
        exchange(remote, local, False, address=local.getsockname())
        exchange(local, remote, False, address=remote.getsockname())
        reconnect_denied(PORTS[0])
        check(accepted() == 0, "Budget spent before grant")

        # The only grant transaction. The nft process exits before sending any traffic.
        lifetime = 4 if expiry else 60
        nft("-f", "-", data=f"add element inet {TABLE} vxlab_gate {{ {SERVER} timeout {lifetime}s }}\n")
        outside = endpoint(socket.SOCK_DGRAM, 19999)
        exchange(remote, outside, False, address=outside.getsockname())
        check(accepted() == 0, "Unexpected service was metered")
        for local, remote in udp:
            for a, b in ((local, remote), (remote, local)):
                before = accepted()
                exchange(a, b, True, address=b.getsockname())
                check(accepted() == before + 30, "UDP/IP bytes did not debit the shared grant")
        tcp = []
        for listener in listeners:
            client = endpoint(socket.SOCK_STREAM)
            before = accepted()
            client.connect(listener.getsockname())
            conn = sockets.enter_context(listener.accept()[0])
            conn.settimeout(.25)
            tcp.append((conn, client))
            exchange(conn, client, True)
            exchange(client, conn, True)
            check(accepted() > before + 4, "TCP traffic bypassed the shared quota")

        if expiry:
            time.sleep(lifetime + .4)
            check(0 < accepted() < LIMIT // 2, "Expiry confused with exhaustion")
        else:
            # Flood only inbound TURN datagrams. SFU, signalling and TCP must also stop.
            local, remote = udp[0]
            for _ in range(32):
                remote.sendto(b"B" * 1024, local.getsockname())
            while True:
                try:
                    local.recv(2048)
                except TimeoutError:
                    break
            check(accepted() > LIMIT - 1052, "Expected a nearly exhausted byte counter")

        final = accepted()
        for local, remote in udp:
            exchange(local, remote, False, address=remote.getsockname())
            exchange(remote, local, False, address=local.getsockname())
        for port, (conn, client) in zip(PORTS, tcp):
            exchange(client, conn, False)
            exchange(conn, client, False)
            reconnect_denied(port)
        check(accepted() == final, "Traffic resumed without a grant")
        print("Passed", "expiry" if expiry else "exhaustion", final, "accepted IP bytes of", LIMIT)


def main():
    check(len(sys.argv) == 1 and os.geteuid() == 0 and sys.flags.isolated, "Restricted QA invocation")
    check(os.environ.get("VX_LAB") == "Vellivex/v-security-suite:qa/messenger-alpha27-budget:github-hosted",
          "Disposable GitHub runner only")
    release = platform.freedesktop_os_release()
    check(release["ID"] == "ubuntu" and release["VERSION_ID"] == "24.04", "Wrong lab image")
    check(net_id() != os.stat("/proc/1/ns/net").st_ino, "Outer network namespace missing")
    for expiry in (False, True):
        scenario(expiry)


if __name__ == "__main__":
    main()
