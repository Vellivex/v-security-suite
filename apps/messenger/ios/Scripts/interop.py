#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Single-use loopback-only JVM fixture. Only public pinned code, no account credentials."""
from pathlib import Path
import json, os, shlex, socketserver, subprocess, sys, time
from prepare import BUILD, CACHE, ROOT, IOS, digest, fetch, run

JARS = [
 ('org/jetbrains/kotlin','kotlin-compiler-embeddable','2.2.21','9588fa696ac5507af764fd5660df6894185e12704ec1bc3f5cb772af4987f295'),
 ('org/jetbrains/kotlin','kotlin-stdlib','2.2.21','6558a3d233da56a20934b32159f9db5f86ed5816ef098f78a2c223dc6abb79dd'),
 ('org/jetbrains','annotations','24.0.1','61666dbce7e42e6c85b43c04fcfb8293a21dcb55b3c80e869270ce42c01a6b35'),
 ('org/jetbrains/kotlin','kotlin-reflect','2.0.21','3ad2fcad0c09ddc0922debab4444d612144b7b465b75a8bb7587e20ddfafd799'),
 ('org/jetbrains/kotlin','kotlin-script-runtime','2.0.21','9c111f8d08ade455566272d561921adc2b2cb6b7a4ccee38d9829c5e3a1ca6a3'),
 ('org/jetbrains/kotlinx','kotlinx-coroutines-core-jvm','1.6.4','c24c8bb27bb320c4a93871501a7e5e0c61607638907b197aef675513d4c820be'),
 ('org/jetbrains/intellij/deps','trove4j','1.0.20200330','c5fd725bffab51846bf3c77db1383c60aaaebfe1b7fe2f00d23fe1b7df0a439d'),
 ('org/json','json','20250517','3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796'),
]

def fixture_input(name, url, pin, *, offline, deadline):
    # Serve only the files verified during setup. No network fallback in tests.
    if offline:
        path = CACHE / name
        if not path.is_file() or digest(path) != pin:
            raise ValueError("Missing or unexpected simulator fixture dependency: " + name)
        return path
    # A hosted runner can lose DNS briefly after simulator shutdown. Retry
    # connection setup only, always with the same URL and expected digest.
    # An unexpected digest, HTTP rejection or TLS error still fails immediately.
    delays = (5, 15, 30, 45)
    for attempt in range(len(delays) + 1):
        try:
            return fetch(name, url, pin)
        except subprocess.CalledProcessError as error:
            if error.returncode not in (5, 6, 7) or attempt == len(delays):
                raise
            delay = delays[attempt]
            if time.monotonic() + delay >= deadline:
                raise
            print(f"Fixture connection unavailable for {name}. Retrying in {delay}s.", flush=True)
            time.sleep(delay)


def jars(*, offline=False):
    deadline = time.monotonic() + 150
    def collect(name, url, pin):
        return fixture_input(name, url, pin, offline=offline, deadline=deadline)
    files=[]
    for group, artifact, version, pin in JARS:
        name = f'{artifact}-{version}.jar'
        files.append(collect(name,f'https://repo.maven.apache.org/maven2/{group}/{artifact}/{version}/{name}',pin))
    files.append(collect('libsignal-client-0.110.0.jar',
        'https://build-artifacts.signal.org/libraries/maven/org/signal/libsignal-client/0.110.0/libsignal-client-0.110.0.jar',
        '00dfa25701212d82dae1e9f42341a856190d9316e36433124dcacedfe28854e8'))
    return files

def prepare(files, check_calls):
    wrapper = BUILD / 'kotlinc'
    cp = shlex.quote(os.pathsep.join(str(f) for f in files[:-2]))
    wrapper.write_text('#!/bin/sh\nexec java -Xmx800m -cp '+cp+' org.jetbrains.kotlin.cli.jvm.K2JVMCompiler "$@"\n')
    wrapper.chmod(0o700)
    common = ['--kotlinc',wrapper,'--stdlib-jar',files[1],'--json-jar',files[-2]]
    peer = [sys.executable, IOS/'Scripts/automatic_peer.py']
    args = [*common,'--signal-jar',files[-1]]
    run(*peer,'build',*args,cwd=ROOT)
    try:
        run(*peer,'self-test',*args,cwd=ROOT)
    finally:
        if check_calls:
            run(sys.executable,IOS/'Scripts/call_interop.py',*common,cwd=ROOT)

class Local(socketserver.StreamRequestHandler):
    def handle(self):
        with subprocess.Popen(self.server.peer,stdin=subprocess.PIPE,stdout=subprocess.PIPE,cwd=ROOT) as child:
            for turn in range(40):
                # Both ends initialise a fresh fixture on the first exchange.
                self.connection.settimeout(90 if turn == 0 else 35)
                row = self.rfile.readline(200001)
                if not row or not row.endswith(b'\n') or len(row) > 200000:
                    break
                if not isinstance(json.loads(row),dict):
                    break
                child.stdin.write(row)
                child.stdin.flush()
                reply = child.stdout.readline(200001)
                if not reply.endswith(b'\n') or len(reply) > 200000:
                    break
                self.wfile.write(reply)
            child.stdin.close()

def serve(files):
    socketserver.TCPServer.allow_reuse_address=True
    with socketserver.TCPServer(('127.0.0.1', 39741), Local) as server:
        server.peer=[sys.executable,IOS/'Scripts/automatic_peer.py','run','--stdlib-jar',files[1],
                     '--json-jar',files[-2],'--signal-jar',files[-1]]
        print('READY', flush=True)
        server.serve_forever()

if __name__=='__main__':
    if sys.argv[1]=='prepare': prepare(jars(),sys.platform=='darwin')
    elif sys.argv[1]=='serve': serve(jars(offline=True))
    else: raise SystemExit('Expected prepare or serve')
