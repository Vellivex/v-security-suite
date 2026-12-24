# SPDX-License-Identifier: GPL-3.0-or-later
"""Disposable Linux CI only. No host uplink, production namespace, grant file or default route."""
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deploy"))
import call_months
from conference_gate import INSIDE, LOCAL, MEDIA_PORT, close_rules, grant_rules, initial_rules

# Like the TURN integration, both addresses belong exclusively to disconnected namespaces.
PEER = "11.22.33.44"
SERVER = """
import select, socket, sys
udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
udp.bind((sys.argv[1], int(sys.argv[2])))
tcp = socket.socket()
tcp.bind(('127.0.0.1', 7880))
tcp.listen()
print('ready', flush=True)
while True:
    for s in select.select([tcp, udp], [], [])[0]:
        if s is tcp:
            connection, _ = tcp.accept()
            with connection:
                connection.settimeout(1)
                try: connection.sendall(connection.recv(4096))
                except OSError: pass
        else:
            msg, peer = udp.recvfrom(2000)
            try: udp.sendto(msg, peer)
            except OSError: pass
"""
PEER_REQUEST = """
import socket, sys
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.settimeout(.5)
for i in range(int(sys.argv[3])):
    s.sendto(b'x' * 160, (sys.argv[1], int(sys.argv[2])))
try: print(int(s.recv(2048) == b'x' * 160))
except TimeoutError: print(0)
"""
PROXY = """
import socket, os, sys
listener = socket.socket(socket.AF_UNIX)
listener.bind(sys.argv[1])
listener.listen()
os.dup2(listener.fileno(), 3, inheritable=True)
os.set_inheritable(3, True)
os.environ.update(LISTEN_PID=str(os.getpid()), LISTEN_FDS='1')
print('ready', flush=True)
os.execl('/lib/systemd/systemd-socket-proxyd', 'systemd-socket-proxyd', '127.0.0.1:7880')
"""


def main():
    if not __debug__ or os.geteuid() != 0:
        raise SystemExit("Use a disposable Linux CI runner as root with assertions enabled.")
    token = uuid4().hex[:10]
    a, b = "conf-qa-" + token, "peer-qa-" + token
    opened, children = [], []

    def run(*args, **kw):
        return subprocess.run(["ip", *args], text=True, check=True, capture_output=True, timeout=10, **kw).stdout

    def nft(script):
        run("netns", "exec", a, "nft", "-f", "-", input=script, env={**os.environ, "TZ": "UTC"})

    def packets():
        table = json.loads(run("netns", "exec", a, "nft", "-j", "list", "chain", "inet", "vx_sfu", "grant"))
        return sum(expr["counter"]["packets"] for item in table["nftables"]
                   for expr in item.get("rule", {}).get("expr", []) if "counter" in expr)

    def spawn(program, *args):
        child = subprocess.Popen(["ip", "netns", "exec", a, sys.executable, "-c", program, *args],
                                 text=True, stdout=subprocess.PIPE)
        children.append(child)
        assert child.stdout.readline().strip() == "ready"

    def ping(count=1):
        return run("netns", "exec", b, sys.executable, "-c", PEER_REQUEST, LOCAL, str(MEDIA_PORT), str(count)).strip() == "1"

    with tempfile.TemporaryDirectory() as tmp:
        endpoint = tmp + "/bridge"
        try:
            for name in (a, b):
                run("netns", "add", name)
                opened.append(name)
            nft(initial_rules())
            run("-n", a, "link", "add", INSIDE, "type", "veth", "peer", "name", "peer0", "netns", b)
            for name, dev, here, there in ((a, INSIDE, LOCAL, PEER), (b, "peer0", PEER, LOCAL)):
                run("-n", name, "addr", "add", here + "/32", "dev", dev)
                for link in ("lo", dev):
                    run("-n", name, "link", "set", link, "up")
                run("-n", name, "route", "add", there + "/32", "dev", dev)
                for family in ("-4", "-6"):
                    assert not run("-n", name, family, "route", "show", "default")
            spawn(SERVER, LOCAL, str(MEDIA_PORT))
            spawn(PROXY, endpoint)
            assert not ping()
            nft(grant_rules(32768, 30))
            assert ping() and packets() == 2
            run("netns", "exec", b, sys.executable, "-c",
                "import socket,sys;s=socket.socket();s.settimeout(.4);assert s.connect_ex((sys.argv[1],7880))!=0", LOCAL)
            with socket.socket(socket.AF_UNIX) as sock:
                sock.settimeout(2)
                sock.connect(endpoint)
                sock.sendall(b"control-check")
                assert sock.recv(1024) == b"control-check"
            assert packets() > 2
            ping(300)
            assert not ping()
            # The following grants exist only in this disconnected test namespace.
            nft(close_rules() + grant_rules(8192, 2))
            assert ping()
            time.sleep(2.2)
            assert not ping()
            nft(close_rules() + grant_rules(8192, 10))
            assert ping()
            nft(close_rules())
            assert not ping()
            table = json.loads(run("netns", "exec", a, "nft", "-j", "list", "table", "inet", "vx_sfu"))
            call_months.check_gate("conference", table["nftables"])
            now = int(time.time())
            nft(call_months.rules("conference", 4096, now, now + 10))
            assert ping()
            ping(100)
            assert not ping()
            nft(close_rules())
            print("PASS conference UDP, private control bridge, combined ceiling, expiry and closure")
        finally:
            for child in children:
                child.kill()
                child.wait(timeout=5)
            for name in reversed(opened):
                run("netns", "delete", name)


if __name__ == "__main__":
    main()
