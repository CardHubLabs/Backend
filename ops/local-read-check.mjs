// Only run against a disposable, seeded local server. These requests issue ad tokens.
import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';

const origin = new URL(process.argv[2] || 'http://127.0.0.1:8080');
assert.equal(origin.protocol,'http:');
assert.equal(origin.hostname,'127.0.0.1');
const base = origin.origin+'/api/v1/';
const concurrency=100;
async function get(path) {
  const response=await fetch(base+path,{redirect:'error',signal:AbortSignal.timeout(10000),
    headers:{'User-Agent':'FoilLocalReadCheck/1'}});
  assert.equal(response.status,200,path+' '+response.status);
  return (await response.json()).data;
}
const policy=await get('selling-policy');
assert.equal(policy.checkoutEnabled,false,'Use the closed local rehearsal server');
assert.equal(policy.businessEnabled,false);
assert.equal((await get('app-config?platform=IOS')).featuresEnabled,false);
for (const path of ['admin/ads','admin/advertisers','users/me/eligibility']) {
  const r=await fetch(base+path,{redirect:'error'});
  assert.ok([401,403].includes(r.status),'Authentication required for '+path);
}
const first=await get('ads/home?platform=WEB');
assert.equal(first?.label,'광고','Seed a synthetic WEB campaign before this test');
assert.equal(await get('ads/home?platform=ANDROID'),null);
assert.match(first.desktopUrl,/^\/api\/v1\/ads\/creatives\/[a-f0-9-]{36}$/);
const image=await fetch(origin.origin+first.desktopUrl,{redirect:'error'});
assert.equal(image.status,200);
assert.equal(image.headers.get('content-type'),'image/png');
assert.ok((await image.arrayBuffer()).byteLength>8);
for (const event of ['impressions','impressions','clicks','clicks']) {
  const response=await fetch(base+'ads/'+event,{method:'POST',redirect:'error',
    headers:{'Content-Type':'application/json','User-Agent':'FoilLocalReadCheck/1'},
    body:JSON.stringify({token:first.token})});
  assert.equal(response.status,200);
}
for (const [path,budget] of [['ads/home?platform=WEB',200],['listings',500],['catalog/cards?query=피카츄',1000]]) {
  const tokens=new Set();
  async function read() {
    const start=performance.now();
    const data=await get(path);
    assert.ok(data);
    if(path.startsWith('ads/')) {
      assert.ok(data.token && !tokens.has(data.token));
      tokens.add(data.token);
    }
    return performance.now()-start;
  }
  await Promise.all(Array.from({length:concurrency},read));
  const samples=[];
  for (let round=0; round<3; round++) samples.push(...await Promise.all(Array.from({length:concurrency},read)));
  samples.sort((a,b)=>a-b);
  const p95=Math.ceil(samples[Math.ceil(samples.length*0.95)-1]);
  console.log(JSON.stringify({path,concurrency,p95,budget}));
  if (p95>budget) process.exitCode=1;
}
