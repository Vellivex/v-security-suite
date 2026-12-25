#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Pack the verified Element Call widget for a nonpersistent WKWebView.

Only the paths in the pinned embedded archive can supply a module or asset.
The widget runs without a listener or custom web protocol. All media workers
and application modules retain the bundled implementation. Preload hints are
omitted as the files are already in memory. No user value is inserted here.
"""
import base64
import gzip
import hashlib
import json
from pathlib import Path
import re
import zipfile

PIN = '96fea12691c89376134d44d632a77b799356b39ec83496c4f49bfa40faae3db7'
PREFIX = 'assets/element-call/assets/'
TYPES = {'js':'text/javascript','css':'text/css','woff':'font/woff','woff2':'font/woff2',
         'json':'application/json','ogg':'audio/ogg','mp3':'audio/mpeg','wasm':'application/wasm',
         'tflite':'application/octet-stream'}

def b64(data):
    return base64.b64encode(data).decode('ascii')

def pack(archive, output):
    if hashlib.sha256(Path(archive).read_bytes()).hexdigest() != PIN:
        raise ValueError('Unexpected conference asset bundle')
    with zipfile.ZipFile(archive) as source:
        index = source.read('assets/element-call/index.html').decode()
        entry, = re.findall(r'src="./assets/([A-Za-z0-9_.-]+\.js)"',index)
        sheets = re.findall(r'href="./assets/([A-Za-z0-9_.-]+\.css)"',index)
        assert len(sheets)==1
        files = {}
        for path in source.namelist():
            ext = path.rsplit('.',1)[-1]
            if not path.startswith(PREFIX) or ext not in TYPES:
                continue
            name = path[len(PREFIX):]
            if not re.fullmatch(r'[A-Za-z0-9_.-]+',name) or name in files:
                raise ValueError('Unexpected widget filename')
            data = source.read(path)
            if ext == 'js':
                # Resolve relative imports against the verified bundle. Lazy
                # dependencies can refer to their importer after it has loaded.
                js = data.decode()
                js = re.sub(r'__vite__mapDeps\(\[[0-9,]+\]\)', '[]', js)
                js = re.sub(r'import\([`"]\./([A-Za-z0-9_.-]+\.js)[`"]\)',
                            r'import(globalThis.vxModuleURLs["\1"])',js)
                data = js.encode()
            files[name] = [TYPES[ext], b64(gzip.compress(data,compresslevel=4,mtime=0))]
    if len(files) < 120 or entry not in files:
        raise ValueError('Incomplete widget')
    # Base64 and archive names have a restricted alphabet. Keep the original
    # feature polyfills and hash the exact combined bootstrap in the page CSP.
    source = Path(__file__).with_name('conference_start.js').read_text(encoding='utf8')
    script = '\n'.join(re.findall(r'<script>(.*?)</script>',index,re.S))
    script += '\n' + source + '\n' + 'vxBoot(' + ','.join(
        json.dumps(x,separators=(',',':')) for x in [entry,sheets[0],files]) + ');'
    if '</script' in script.lower():
        raise ValueError('Unsafe inline script')
    seal = b64(hashlib.sha256(script.encode()).digest())
    policy = (f"default-src 'none'; script-src 'sha256-{seal}' blob: 'wasm-unsafe-eval'; "
              "style-src 'unsafe-inline' blob:; font-src blob: data:; img-src data: blob:; "
              "media-src blob:; worker-src blob:; frame-src 'none'; form-action 'none'; "
              "base-uri 'none'; object-src 'none'; connect-src blob: data: "
              "https://messenger.vellivex.com wss://messenger.vellivex.com")
    prefix = ('<!doctype html><html lang="en"><head><meta charset="UTF-8">'
              '<meta name="referrer" content="no-referrer">'
              f'<meta http-equiv="Content-Security-Policy" content="{policy}">'
              '<meta name="viewport" content="viewport-fit=cover,width=device-width,initial-scale=1">'
              '<title>Vellivex</title></head><body class="no-theme"><div id="root"></div>')
    output.write_text(prefix+'<script>'+script+'</script></body></html>',encoding='utf8')

if __name__ == '__main__':
    import sys
    pack(Path(sys.argv[1]),Path(sys.argv[2]))
