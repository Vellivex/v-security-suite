// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// The original camera feeds only this local, muted view. A PC receives the
// output of a second canvas which is never drawn with an unmasked frame.
window.VellivexCameraMask = (camera, rear, failed) => {
  if (camera.kind !== 'video' || camera.readyState !== 'live') throw Error();
  const source = document.createElement('video');
  source.muted = true;
  source.playsInline = true;
  source.srcObject = new MediaStream([camera]);
  const full = {x:0,y:0,w:1,h:1};
  const frame = document.createElement('canvas');
  const output = document.createElement('canvas');
  const tiny = document.createElement('canvas');
  const ctx = frame.getContext('2d',{alpha:false});
  const safe = output.getContext('2d',{alpha:false});
  const low = tiny.getContext('2d',{alpha:false});
  if (!ctx || !safe || !low) throw Error();
  const dimensions = camera.getSettings?.() || {};
  let width = dimensions.width || 640, height = dimensions.height || 480;
  function reset(w,h) {
    if (![w,h].every(x => Number.isFinite(x) && x > 0 && x <= 4096)) throw Error();
    width = output.width = frame.width = w;
    height = output.height = frame.height = h;
    safe.fillStyle = '#000';
    safe.fillRect(0,0,width,height);
  }
  reset(width,height);
  const track = output.captureStream(15).getVideoTracks()[0];
  if (!track || track === camera) throw Error();
  let closed = false, panel, handle, boxes = [full], cover = false;
  function closeEditor() {
    panel?.remove();
    panel = undefined;
    source.remove();
  }
  function close() {
    if (closed) return;
    closed = true;
    closeEditor();
    clearInterval(handle);
    camera.onended = track.onended = null;
    camera.stop();
    track.stop();
    source.pause();
    source.srcObject = null;
    for (const surface of [output,frame,tiny]) surface.width = surface.height = 1;
  }
  function failure() { if (!closed) { close(); failed(); } }
  function mask({x,y,w,h}) {
    const left = Math.max(0,Math.floor(x*width)-2), top = Math.max(0,Math.floor(y*height)-2);
    const right = Math.min(width,Math.ceil((x+w)*width)+2), bottom = Math.min(height,Math.ceil((y+h)*height)+2);
    const ww = right-left, hh = bottom-top;
    if (ww < 1 || hh < 1) throw Error();
    if (!cover) {
      // Downsample before interpolation so the output remains obscured on
      // WebViews without canvas filters. Never composite a raw source layer.
      tiny.width = Math.max(1,Math.min(9,Math.floor(ww/16)));
      tiny.height = Math.max(1,Math.min(9,Math.floor(hh/16)));
      low.drawImage(frame,left,top,ww,hh,0,0,tiny.width,tiny.height);
    }
    ctx.fillStyle = 'black';
    ctx.fillRect(left,top,ww,hh);
    if (!cover) {
      ctx.imageSmoothingEnabled = true;
      ctx.drawImage(tiny,left,top,ww,hh);
    }
  }
  function draw() {
    if (closed) return;
    try {
      if (camera.readyState !== 'live') throw Error();
      if (!source.videoWidth || !source.videoHeight || source.readyState < 2) return;
      if (width !== source.videoWidth || height !== source.videoHeight) {
        boxes = [full];
        closeEditor();
        reset(source.videoWidth,source.videoHeight);
      }
      ctx.drawImage(source,0,0,width,height);
      for (const box of panel || !boxes.length ? [full] : boxes) mask(box);
      safe.drawImage(frame,0,0);
    } catch { failure(); }
  }
  function edit() {
    if (closed || panel) return;
    const dialog = panel = document.createElement('div');
    dialog.id = 'mask-editor';
    dialog.setAttribute('role','dialog');
    dialog.setAttribute('aria-label','Adjust outgoing video mask');
    dialog.style.cssText='position:fixed;inset:0;z-index:2147483647;background:#0b131e;color:white;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:16px;font:16px system-ui;gap:8px;overflow:auto';
    const help = document.createElement('div');
    help.textContent = 'Local preview only. Drag over each area to hide. Masks stay fixed if you move. The whole picture stays hidden while you edit.';
    const stage = document.createElement('div');
    stage.style.cssText='position:relative;touch-action:none;flex-shrink:0';
    stage.style.width = 'min(88vw,' + (42*width/height) + 'vh)';
    stage.style.aspectRatio = width+'/'+height;
    source.style.cssText = 'display:block;width:100%;height:100%;pointer-events:none';
    source.style.transform = rear ? 'none' : 'scaleX(-1)';
    stage.append(source);
    const actions = document.createElement('div');
    actions.style.cssText='display:flex;flex-wrap:wrap;justify-content:center;gap:6px';
    let draft = [], start;
    function button(label,click) {
      const b = document.createElement('button');
      b.style.cssText='background:#174572;border:none;border-radius:16px;color:white;padding:10px 14px;font:15px system-ui;min-height:44px';
      b.textContent = label;
      b.onclick = click;
      actions.append(b);
      return b;
    }
    function paint(areas) {
      stage.querySelectorAll('span').forEach(el=>el.remove());
      for (const box of areas) {
        const shape = document.createElement('span');
        shape.style.cssText='position:absolute;outline:2px solid white;pointer-events:none;background:#102d50bb;box-sizing:border-box';
        Object.assign(shape.style,{left:box.x*100+'%',top:box.y*100+'%',width:box.w*100+'%',height:box.h*100+'%'});
        stage.append(shape);
      }
    }
    const point = e => {
      const rect = stage.getBoundingClientRect();
      const bound = val => Math.max(0,Math.min(1,val));
      return {x:bound((e.clientX-rect.left)/rect.width),y:bound((e.clientY-rect.top)/rect.height)};
    };
    function region(e) {
      const p = point(e);
      return {x:Math.min(p.x,start.x),y:Math.min(p.y,start.y),w:Math.abs(p.x-start.x),h:Math.abs(p.y-start.y)};
    }
    stage.onpointerdown = e => {
      if (start || draft.length >= 12 || !e.isPrimary) return;
      stage.setPointerCapture(e.pointerId);
      start = {...point(e),id:e.pointerId};
    };
    stage.onpointermove = e => { if (start?.id === e.pointerId) paint([...draft,region(e)]); };
    stage.onpointerup = e => {
      if (start?.id !== e.pointerId) return;
      const box = region(e);
      if (box.w >= .035 && box.h >= .035) draft.push(box);
      start = undefined;
      paint(draft);
    };
    stage.onpointercancel = () => { start = undefined; paint(draft); };
    button('Undo',()=>{ draft.pop(); paint(draft); });
    button('Whole frame',()=>{ draft = [full]; paint(draft); });
    function apply(solid) {
      if (dialog !== panel || closed || start) return;
      boxes = draft.length ? draft.map(b=>({...b,x:rear?b.x:1-b.w-b.x})) : [full];
      cover = solid;
      closeEditor();
      draw();
    }
    button('Blur',()=>apply(false));
    button('Solid cover',()=>apply(true));
    button('Cancel',()=>{ closeEditor(); draw(); });
    dialog.append(help,stage,actions);
    draw();
    document.body.append(dialog);
  }
  camera.onended = track.onended = failure;
  handle = setInterval(draw,66);
  source.play().catch(failure);
  return {track,edit,close};
};
