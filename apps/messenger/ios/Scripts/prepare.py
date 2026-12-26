#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Rebuild a local, unsigned Xcode project from pinned public dependencies."""
import hashlib, os, shutil, subprocess, sys
from pathlib import Path

IOS = Path(__file__).resolve().parents[1]
ROOT = IOS.parents[2]
BUILD = IOS / 'build'
CACHE = BUILD / 'cache'
PUBLIC = ROOT / 'apps/messenger/android/app/src/main/assets'
SIGNAL = '0.110.0'
MATRIX = '26.12.21'

def run(*args, **kwargs):
    return subprocess.run([str(s) for s in args], check=True, **kwargs)

def digest(file):
    h = hashlib.sha256()
    with file.open('rb') as fp:
        for data in iter(lambda: fp.read(65536), b''):
            h.update(data)
    return h.hexdigest()

def fetch(name, url, sha):
    CACHE.mkdir(parents=True, exist_ok=True)
    target = CACHE / name
    if not target.is_file() or digest(target) != sha:
        print('Verifying', name, flush=True)
        run('curl', '-qfsSL', '--proto', '=https', '--proto-redir', '=https',
            '--retry', '3', '--max-time', '450', url, '-o', target)
    if digest(target) != sha:
        raise ValueError('Unexpected digest for ' + name)
    return target

def tree(name):
    folder = BUILD / name
    if folder.is_dir():
        shutil.rmtree(folder)
    folder.mkdir(parents=True)
    return folder

def prepare():
    ioslib = fetch('signal-ios.zip', f'https://build-artifacts.signal.org/libraries/libsignal-client-ios-build-v{SIGNAL}.xcframework.zip',
                   '95ffe7dade92a6859e82f242765b682f388f40a37785d009bf98f31600ba66c8')
    wrapper = fetch('signal.tgz',f'https://codeload.github.com/signalapp/libsignal/tar.gz/refs/tags/v{SIGNAL}',
                    '9a0567ba352eb590484258b6699e2e3cef79a7015811243003107c0088aa6279')
    sdk = fetch('matrix.tgz', f'https://codeload.github.com/matrix-org/matrix-rust-components-swift/tar.gz/refs/tags/{MATRIX}',
                '569f823b9921a0ad989239e1b59c7f2b40658e542d438b2aad20f8f919092631')
    ffi = fetch('matrix-ios.zip', f'https://github.com/matrix-org/matrix-rust-components-swift/releases/download/{MATRIX}/MatrixSDKFFI.xcframework.zip',
                'd09f421732acb445d4fc57e1e7b99d5e91fd8706807bbcf02dcfc56b80e309d8')
    generator = fetch('xcodegen.zip', 'https://github.com/yonaskolb/XcodeGen/releases/download/2.49.1/xcodegen.zip',
                      '85a9fc411a8d0c1679093b9cd56f6cc4d6b360758eb8a0819cc730e10730f63b')
    aar = fetch('element-call.aar', 'https://repo.maven.apache.org/maven2/io/element/android/element-call-embedded/0.28.2/element-call-embedded-0.28.2.aar',
                '96fea12691c89376134d44d632a77b799356b39ec83496c4f49bfa40faae3db7')
    for name, archive, binary in [('matrix',sdk,ffi),('libsignal',wrapper,ioslib)]:
        folder = tree(name)
        run('tar','-xzf',archive,'--strip-components','1','-C',folder)
        run('unzip','-oq',binary,'-d',folder)
    # Use the release archives directly. Remove documentation plugin resolution.
    (BUILD/'libsignal/Package.swift').write_text("""// swift-tools-version:6.0
import PackageDescription
let package = Package(name: "LibSignalClient", platforms: [.iOS(.v15)],
    products: [.library(name:"LibSignalClient", targets:["LibSignalClient"])], targets:[
      .systemLibrary(name:"SignalFfi", path:"swift/Sources/SignalFfi"),
      .binaryTarget(name:"LibSignalFfi", path:"LibSignalFfi.xcframework"),
      .target(name:"LibSignalClient", dependencies:["SignalFfi","LibSignalFfi"],
              path:"swift/Sources/LibSignalClient", swiftSettings:[.enableExperimentalFeature("StrictConcurrency")])
    ])
""")
    matrix = BUILD / 'matrix/Package.swift'
    upstream = matrix.read_text()
    old = 'url: url, checksum: checksum'
    if upstream.count(old) != 1: raise ValueError('Matrix package layout changed')
    matrix.write_text(upstream.replace(old, 'path: "MatrixSDKFFI.xcframework"'))
    box = tree('Resources')
    shutil.copytree(PUBLIC/'messenger-call', box/'messenger-call')
    from verify_android import PINS
    (box/'messenger-check').mkdir()
    for name in ('index.html', 'probe.js'):
        probe = PUBLIC/'messenger-check'/name
        if probe.is_symlink() or digest(probe) != PINS['assets/messenger-check/'+name]:
            raise ValueError('Changed relay check ' + name)
        shutil.copy2(probe, box/'messenger-check'/name)
    gifs = [k for k in PINS if k.startswith("assets/reaction-gifs/")]
    if len(gifs) != 10: raise ValueError("Review the offline reaction list")
    (box/'reaction-gifs').mkdir()
    for key in gifs:
        asset = PUBLIC.parent / key
        if asset.is_symlink() or digest(asset) != PINS[key]:
            raise ValueError("Changed reaction file " + asset.name)
        shutil.copy2(asset, box/'reaction-gifs'/asset.name)
    for name in ('messenger-hardened-issuer.spki.b64','libsignal-AGPL-3.0.txt'):
        shutil.copy2(PUBLIC/name, box/name)
    for asset in ('apps/cipher/protocol.js','apps/vault/crypto.js'):
        shutil.copy2(ROOT/asset,box/Path(asset).name)
    indicators = PUBLIC/'vguard-indicators-v1.txt'
    if digest(indicators) != 'dfb7202d5bc45fa79aa88f544fcd9b467b9dd2dbc1b580c20e723a09e65451e3':
        raise ValueError('Unexpected signed VGuard starter list')
    shutil.copy2(indicators, box/indicators.name)
    worker = box/'messenger-call/media-library.js'
    with worker.open('wb') as output:
        run('node','--input-type=module','-e',
            "import {library} from './scripts/messenger-call-worker.mjs';process.stdout.write(library)",
            cwd=ROOT,env=dict(os.environ,MESSENGER_ELEMENT_BUNDLE=str(aar)),stdout=output)
    if digest(worker) != '55ca72c59dd25aac10091e5ff9a916a52d16e43c23828d903cdd75ead9968515':
        raise ValueError('Media dependency mismatch')
    run(sys.executable,'-B',IOS/'Scripts/conference_assets.py',aar,box/'messenger-call/conference.html')
    run('node',IOS/'Scripts/package_icon.mjs')
    run('unzip','-oq',generator,'-d',tree('tools'))
    shutil.copy2(IOS/'project.yml',BUILD/'project.yml')
    if sys.platform == 'darwin':
        run(BUILD/'tools/xcodegen/bin/xcodegen','generate','--spec','project.yml',cwd=BUILD)
    else:
        print('Verified inputs only. Generating the Xcode project requires macOS.')

if __name__ == '__main__':
    prepare()
