#!/usr/bin/env python3
"""Privileged synthetic CI only. Both ends live in newly created namespaces with no external route."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from uuid import uuid4
from datetime import datetime, timezone, timedelta

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"deploy"))
import call_months
from turn_budget import ADDRESS, Budget, initial_rules, closed_rules
from turn_network import self_relay_rules


def main():
    if os.geteuid()!=0:
        raise SystemExit("Run on a disposable runner with permission to create synthetic namespaces.")
    suffix=uuid4().hex[:8]
    relay="vxqa-a-"+suffix; peer="vxqa-b-"+suffix
    a="a"+suffix; b="b"+suffix
    # 11.22.33.44 is assigned locally solely to the peer namespace. There is no uplink/default route.
    other="11.22.33.44"
    def run(*cmd, **kwargs):
        return subprocess.run(cmd,text=True,check=True,**kwargs)
    def apply(rules):
        run("ip","netns","exec",relay,"nft","-f","-",input=rules, env={**os.environ, "TZ": "UTC"})
    def burst(sender,receiver,source,destination,port,count=25):
        receiver_code="""import socket,sys,time
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM);s.bind((sys.argv[1],int(sys.argv[2])));s.settimeout(.06)
print('ready',flush=True);n=0; until=time.monotonic()+.7
while time.monotonic()<until:
 try:s.recvfrom(1024); n+=1
 except TimeoutError:pass
print(n,flush=True)"""
        p=subprocess.Popen(["ip","netns","exec",receiver,sys.executable,"-c",receiver_code,destination,str(port)],
                           text=True,stdout=subprocess.PIPE)
        try:
            assert p.stdout.readline().strip()=="ready"
            sender_code = """import errno, socket, sys
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
    s.bind((sys.argv[1], int(sys.argv[5])))
    for _ in range(int(sys.argv[4])):
        try:
            s.sendto(b'x' * 128, (sys.argv[2], int(sys.argv[3])))
        except PermissionError as exc:
            # A local nftables output drop can report EPERM directly to sendto.
            if exc.errno != errno.EPERM:
                raise
"""
            run("ip", "netns", "exec", sender, sys.executable, "-c", sender_code,
                source, ADDRESS if destination=="11.22.33.45" else destination, str(port), str(count),
                "49164" if source=="11.22.33.45" else "0")
            result=int(p.stdout.readline()); assert p.wait(timeout=3)==0
            return result
        finally:
            if p.poll() is None:p.kill();p.wait()

    run("ip","netns","add",relay)
    try:
        run("ip","netns","add",peer)
        try:
            apply(initial_rules())
            run("ip","-n",relay,"link","add",a,"type","veth","peer","name",b,"netns",peer)
            for ns,dev,addr,neighbor in [(relay,a,ADDRESS,other),(peer,b,other,ADDRESS)]:
                run("ip","-n",ns,"addr","add",addr+"/32","peer",neighbor+"/32","dev",dev)
                run("ip","-n",ns,"link","set",dev,"up")
                run("ip","-n",ns,"link","set","lo","up")
                assert "default" not in run("ip","-n",ns,"route","show",capture_output=True).stdout
            with tempfile.TemporaryDirectory() as root:
                now=datetime.now(timezone.utc)
                bgt=Budget(Path(root)/"journal",apply=apply)
                assert burst(relay,peer,ADDRESS,other,9900)==0
                bgt.approve(now.strftime("%Y-%m"),4096,16384,8192,now+timedelta(minutes=5))
                bgt.grant(1024,90)
                a_count=burst(peer,relay,other,ADDRESS,3478,3)
                b_count=burst(relay,peer,ADDRESS,other,9900)
                assert a_count==3 and 0<b_count<6 and (a_count+b_count)*156<=1024,(a_count,b_count)
                assert burst(peer,relay,other,ADDRESS,3478)==0
                bgt.grant(1024,2);time.sleep(2.2)
                assert burst(relay,peer,ADDRESS,other,9900)==0
                bgt.grant(2048,30);apply(closed_rules())
                assert burst(relay,peer,ADDRESS,other,9900)==0
                try:bgt.grant(1,30)
                except ValueError:pass
                else:raise AssertionError("Exhausted journal allowed a further grant")
            # Same disconnected pair, now using the monthly worker's actual rules.
            entries = json.loads(run("ip", "netns", "exec", relay, "nft", "-j", "list", "table",
                                     "inet", "vx_budget", capture_output=True).stdout)["nftables"]
            call_months.check_gate("relay", entries)
            start_epoch = int(time.time())
            apply(call_months.rules("relay", 1024, start_epoch, start_epoch + 30))
            assert burst(peer, relay, other, ADDRESS, 3478, 2) == 2
            assert 0 < burst(relay, peer, ADDRESS, other, 9900) < 6
            assert burst(peer, relay, other, ADDRESS, 3478) == 0
            apply(closed_rules())
            # Both edges use the namespace transit address, even for a relay
            # socket on the advertised public IP. No packets leave this pair.
            public = "11.22.33.45"
            run("ip", "-n", relay, "route", "add", "local", public + "/32", "dev", "lo")
            apply(self_relay_rules(public))
            with tempfile.TemporaryDirectory() as root:
                bgt=Budget(Path(root)/"journal",apply=apply)
                bgt.approve(now.strftime("%Y-%m"),4096,16384,8192,now+timedelta(minutes=5))
                assert burst(peer,relay,other,public,49163,2)==0
                bgt.grant(4096,30)
                assert burst(peer,relay,other,public,49163,2)==2
                assert burst(relay,peer,public,other,9901,2)==2
                apply(closed_rules())
                assert burst(peer,relay,other,public,49163,2)==0
                assert burst(relay,peer,public,other,9901,2)==0
            # Two relay allocations on this same EC2 public address must observe the
            # public source that the peer authorized, including the reverse packet.
            observe = """import socket,sys
addr, public = sys.argv[1:]
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as a, socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as b:
    a.bind((public, 49160))
    b.bind((public, 49161))
    a.settimeout(2)
    b.settimeout(2)
    a.sendto(b'first', (public, 49161))
    assert b.recvfrom(128) == (b'first', (public, 49160))
    b.sendto(b'second', (public, 49160))
    assert a.recvfrom(128) == (b'second', (public, 49161))
"""
            run("ip", "netns", "exec", relay, sys.executable, "-c", observe, ADDRESS, public)
            print("Passed closed default, shared ingress/egress hard stop, monotonic expiry and nonrenewable durable budget.")
        finally:
            run("ip","netns","delete",peer)
    finally:
        run("ip","netns","delete",relay)


if __name__=="__main__":main()
