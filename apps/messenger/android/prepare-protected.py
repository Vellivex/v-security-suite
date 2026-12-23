# SPDX-License-Identifier: GPL-3.0-or-later
"""Prepare the exact Signal client classes, production JNI libraries and notices.
Use the existing Matrix Android TLS verifier. Do not load testing or desktop JNI."""
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED
import hashlib, io, os, shutil, subprocess, sys, tempfile

VERSION = '0.110.0'
CLIENT = '00dfa25701212d82dae1e9f42341a856190d9316e36433124dcacedfe28854e8'
ANDROID = 'e1befd95c7f77a991d0b39238348d12f16b74530bafb376d6add9b4070c5e73d'
NATIVE = {
    'arm64-v8a': 'f97595cef188ef3b13648d8f7b9278e4dac900a9fc513d606dd66cbe118fe66c',
    'x86_64': '4b51fb18885819f5449a76a2de9818fbace47c48e34ffa546135ec6da6ce7f91',
}

def check(value, digest):
    if hashlib.sha256(value).hexdigest() != digest:
        raise ValueError('Unexpected protected messaging input')
    return value

def fetch(module, ext, expected):
    filename = module + '-' + VERSION + '.' + ext
    cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home()/'.gradle'))/'caches'/'vellivex-protected'/VERSION
    cache.mkdir(mode=0o700,parents=True,exist_ok=True)
    target=cache/filename
    if not target.is_file():
        with tempfile.TemporaryDirectory(dir=cache) as temp:
            tmp=Path(temp)/filename
            url='https://build-artifacts.signal.org/libraries/maven/org/signal/'+module+'/'+VERSION+'/'+filename
            subprocess.run(['curl','-qfsSL','--proto','=https','--proto-redir','=https','--retry','3','--max-time','300',url,'-o',tmp],check=True)
            check(tmp.read_bytes(),expected)
            os.replace(tmp,target)
    check(target.read_bytes(),expected)
    return target

def prepare(client,android,out,strip):
    check(client.read_bytes(),CLIENT)
    check(android.read_bytes(),ANDROID)
    if out.is_symlink() or out.name!='protectedMessaging':
        raise ValueError("Invalid output directory")
    if out.exists():shutil.rmtree(out)
    out.mkdir(parents=True)
    with ZipFile(client) as api, ZipFile(android) as mobile, ZipFile(io.BytesIO(mobile.read("classes.jar"))) as support:
        with ZipFile(out/'protocol.jar','x') as jar:
            seen=set()
            for source in (api,support):
                for name in sorted(source.namelist()):
                    if not (name.startswith('org/signal/') and name.endswith('.class') or
                            name in ('META-INF/libsignal-client.kotlin_module','META-INF/proguard/libsignal.pro')):
                        continue
                    if name in seen:raise ValueError('Duplicate library class')
                    seen.add(name)
                    jar.writestr(ZipInfo(name),source.read(name),compress_type=ZIP_DEFLATED)
            if 'org/signal/libsignal/protocol/SessionCipher.class' not in seen:raise ValueError('Client missing')
        assets=out/'assets'
        assets.mkdir()
        (assets/'libsignal-notices.md').write_bytes(check(mobile.read('assets/acknowledgments/libsignal.md'),
            '5a5ab85e128d096fe41364ced03a75a143eba5b6c0d473a4e60ec88f424a53f3'))
        for abi,digest in NATIVE.items():
            name='jni/'+abi+'/libsignal_jni.so'
            path=out/name
            path.parent.mkdir(parents=True)
            path.write_bytes(check(mobile.read(name),digest))
            if strip:
                subprocess.run([strip,'--strip-unneeded',path],check=True)
                if not 5_000_000 < path.stat().st_size < 22_000_000:raise ValueError('Native packaging failed')

if __name__=='__main__':
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/nonexistent")
    tools=sorted(sdk.glob('ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-strip'))
    tool=tools[-1] if tools else shutil.which('llvm-strip')
    if not tool:raise RuntimeError('Install the Android NDK or LLVM strip tool before building Messenger.')
    prepare(fetch('libsignal-client','jar',CLIENT),fetch('libsignal-android','aar',ANDROID),Path(sys.argv[1]),tool)
