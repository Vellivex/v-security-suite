// SPDX-License-Identifier: AGPL-3.0-only
// The bootstrap runs once, before untrusted widget events can arrive.
async function vxBoot(entry, sheet, files) {
  'use strict';
  try {
    const urls = Object.create(null), sources = Object.create(null);
    const local = name => {
      if (!Object.hasOwn(urls,name)) throw Error();
      return urls[name];
    };
    const packed = async name => {
      const [type,value]=files[name];
      const stream=new Blob([Uint8Array.from(atob(value),c=>c.charCodeAt(0))])
        .stream().pipeThrough(new DecompressionStream('gzip'));
      return new Blob([await new Response(stream).arrayBuffer()],{type});
    };
    for(const name of Object.keys(files)) {
      const blob=await packed(name);
      if (/\.(js|css)$/.test(name)) sources[name]=await blob.text();
      else urls[name]=URL.createObjectURL(blob);
      delete files[name];
    }
    function moduleURL(name) {
      if(Object.hasOwn(urls,name)) return local(name);
      if (!name.endsWith('.js') || !Object.hasOwn(sources,name)) throw Error();
      let js=sources[name];
      delete sources[name];
      js=js.replace(/(from|import)"\.\/([a-z0-9_.-]+\.js)"/gi,
        (_,prefix,other)=>prefix+JSON.stringify(moduleURL(other)));
      js=js.replace(/new URL\(`([a-z0-9_.-]+)`,import\.meta\.url\)/gi,
        (_,asset)=>'new URL('+JSON.stringify(asset.endsWith('.js')?moduleURL(asset):local(asset))+')');
      urls[name]=URL.createObjectURL(new Blob([js],{type:'text/javascript'}));
      return local(name);
    }
    const launch=moduleURL(entry);
    for (const name of Object.keys(sources)) if (name.endsWith('.js')) moduleURL(name);
    Object.defineProperty(globalThis,'vxModuleURLs',{value:Object.freeze(urls)});
    const style=document.createElement('style');
    style.textContent=sources[sheet].replace(/url\(\.\/([a-z0-9_.-]+)\)/gi,
      (_,name)=>'url("'+local(name)+'")');
    document.head.append(style);
    const remote=window.fetch.bind(window);
    window.fetch=(input,options)=>{
      const url=new URL(input instanceof Request ? input.url : input,location.href);
      if(url.href==='https://call.invalid/element-call/config.json' || url.href==='https://call.invalid/config.json') {
        if ((options?.method || input?.method || 'GET')!=='GET') return Promise.reject(Error());
        return Promise.resolve(new Response('{"matrix_rtc_mode":"compatibility"}',
          {headers:{'Content-Type':'application/json'}}));
      }
      return remote(input,options);
    };
    await import(launch);
  } catch {
    window.VellivexCallHost?.postMessage('conference-assets-unavailable');
    document.getElementById('root').textContent='Conference unavailable';
  }
}
