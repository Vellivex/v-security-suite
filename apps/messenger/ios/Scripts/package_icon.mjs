// SPDX-License-Identifier: AGPL-3.0-only
// Export the existing Android 64-unit launcher vector as a single-size iOS
// asset. Support only the two closed line paths used by this brand asset.
import {readFile, writeFile, mkdir} from 'node:fs/promises';
import {crc32, deflateSync} from 'node:zlib';
import assert from 'node:assert/strict';

const xml = await readFile(new URL('../../android/app/src/main/res/mipmap-anydpi/ic_vellivex_launcher.xml',import.meta.url),'utf8');
const paths = [...xml.matchAll(/<path android:fillColor="#([0-9A-F]{6})" android:pathData="([^"]+)"\s*\/>/g)];
assert.equal(paths.length,2);
assert.equal(paths[0][1],'000000');
assert.equal(paths[1][1],'A5E5ED');
const adaptive = await readFile(new URL('../../android/app/src/main/res/mipmap-anydpi-v26/ic_vellivex_launcher.xml',import.meta.url),'utf8');
assert.ok(adaptive.includes('<background android:drawable="@android:color/black" />'));
assert.ok(adaptive.includes(paths[1][0]));
const manifest = await readFile(new URL('../../android/app/src/main/AndroidManifest.xml',import.meta.url),'utf8');
for (const field of ['icon','roundIcon'])
  assert.ok(manifest.includes('android:'+field+'="@mipmap/ic_vellivex_launcher"'));
assert.equal(paths[0][2], 'M0,0h64v64h-64z');
assert.equal(paths[1][2], 'M6,10h12l14,32 14,-32h12L38,56H26zM25,10h14l-7,16z');
const base = Buffer.from(paths[0][1],'hex'), mark = Buffer.from(paths[1][1],'hex');
const polygons = [
  [[6,10],[18,10],[32,42],[46,10],[58,10],[38,56],[26,56]],
  [[25,10],[39,10],[32,26]]
];
// Verify the actual adaptive transform against the 66 dp circular safe zone.
const attribute = name => Number(adaptive.match(new RegExp('android:'+name+'="([0-9.]+)"'))?.[1]);
const px=attribute('pivotX'), py=attribute('pivotY');
const sx=attribute('scaleX'), sy=attribute('scaleY');
assert.equal(attribute('viewportWidth'),108);
assert.equal(attribute('viewportHeight'),108);
assert.equal(px+attribute('translateX'),54);
assert.equal(py+attribute('translateY'),54);
assert.ok(sx===sy && sx>0);
for (const polygon of polygons) {
  for (const [x,y] of polygon) assert.ok(Math.hypot((x-px)*sx,(y-py)*sy) <= 33);
}
const size = 1024, scale = size/64, stride = 3*size+1;
const rgb = Buffer.alloc(size*stride);
for(let y=0;y<size;y++) {
  // Scan the monochrome vector with eight vertical samples per output row.
  const coverage = new Float64Array(size);
  for (let step=0;step<8;step++) {
    const v=(y+(step+0.5)/8)/scale;
    for(const polygon of polygons) {
      const hits=[];
      for(let i=0;i<polygon.length;i++) {
        const [ax,ay]=polygon[i], [bx,by]=polygon[(i+1)%polygon.length];
        if ((ay>v)!==(by>v)) hits.push(scale*(ax+(v-ay)*(bx-ax)/(by-ay)));
      }
      hits.sort((a,b)=>a-b);
      assert.equal(hits.length%2,0);
      for(let i=0;i<hits.length;i+=2) {
        const a=hits[i],b=hits[i+1];
        for(let x=Math.floor(a); x<b; x++) coverage[x]+=(Math.min(x+1,b)-Math.max(x,a))/8;
      }
    }
  }
  for(let x=0;x<size;x++) for(let c=0;c<3;c++)
    rgb[y*stride+1+3*x+c]=Math.round(base[c]+coverage[x]*(mark[c]-base[c]));
}
// No alpha or pale frame. Check the exported RGB scanlines before compression.
const black = Buffer.alloc(stride);
for (let y=0;y<size;y++) {
  const row=rgb.subarray(y*stride,(y+1)*stride);
  if (y<10*scale || y>=56*scale) assert.ok(row.equals(black));
  else {
    const margin=6*scale*3;
    assert.ok(row.subarray(0,1+margin).equals(black.subarray(0,1+margin)));
    assert.ok(row.subarray(-margin).equals(black.subarray(-margin)));
  }
}
const at=(x,y)=>rgb.subarray(y*stride+1+3*x,y*stride+4+3*x);
assert.ok(at(32*scale,48*scale).equals(mark));
assert.ok(at(32*scale,32*scale).equals(base));
console.log('PASS opaque black launcher background, original iPhone mark and adaptive Android safe area');
const integer = n=>{const b=Buffer.alloc(4);b.writeUInt32BE(n);return b;};
function chunk(type,bytes) {
  const data=Buffer.concat([Buffer.from(type,'ascii'),bytes]);
  return Buffer.concat([integer(bytes.length),data,integer(crc32(data))]);
}
const png = Buffer.concat([
  Buffer.from('89504e470d0a1a0a','hex'),
  chunk('IHDR',Buffer.concat([integer(size),integer(size),Buffer.from([8,2,0,0,0])])),
  chunk('IDAT',deflateSync(rgb)),chunk('IEND',Buffer.alloc(0))
]);
const root=new URL('../build/AppAssets.xcassets/',import.meta.url);
const icon=new URL('AppIcon.appiconset/',root);
await mkdir(icon,{recursive:true});
const info = {version:1,author:'xcode'};
await writeFile(new URL('Contents.json',root),JSON.stringify({info}));
await writeFile(new URL('Vellivex.png',icon),png);
await writeFile(new URL('Contents.json',icon),JSON.stringify({info,images:[
  {idiom:'universal',platform:'ios',size:'1024x1024',filename:'Vellivex.png'}
]}));
