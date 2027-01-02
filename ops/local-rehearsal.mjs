// Run after bootJar. No project .env, real database, external provider or AWS credentials are needed.
import {execFileSync,spawn} from 'node:child_process';
import {once} from 'node:events';
import {readdirSync,readFileSync} from 'node:fs';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';
import {randomUUID} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import assert from 'node:assert/strict';

const cwd=fileURLToPath(new URL('../',import.meta.url));
const jar=readdirSync(join(cwd,'build','libs')).filter(f=>f.endsWith('.jar') && !f.endsWith('-plain.jar'));
assert.equal(jar.length,1,'Build one executable JAR first');
const java=process.env.JAVA_HOME?join(process.env.JAVA_HOME,'bin','java'):'java';
const docker=(args,input)=>execFileSync('docker',args,{encoding:'utf8',input,windowsHide:true}).trim();
const password=randomUUID();
const id=docker(['run','-d','--rm','--pull=never','-p','127.0.0.1::5432','-e','POSTGRES_DB=foil_test',
  '-e','POSTGRES_USER=cardhub','-e','POSTGRES_PASSWORD='+password,'postgres:16-alpine']);
assert.match(id,/^[a-f0-9]{64}$/);
const sql=(input,...vars)=>docker(['exec','-i',id,'psql','-X','-qAt','-v','ON_ERROR_STOP=1',
  '-U','cardhub','-d','foil_test',...vars],input);
const script=path=>readFileSync(join(cwd,'ops',path),'utf8');
let app;
try {
  const dbPort=docker(['port',id,'5432/tcp']).split(':').at(-1);
  assert.match(dbPort,/^[0-9]+$/);
  const env=Object.fromEntries(Object.entries(process.env).filter(([k])=>
    /^(PATH|SystemRoot|TEMP|TMP|LANG|HOME|USERPROFILE|JAVA_HOME)$/i.test(k)));
  Object.assign(env,{SPRING_PROFILES_ACTIVE:'local',CARDHUB_WORKER_ENABLED:'true',CARDHUB_BUSINESS_ENABLED:'false',
    CARDHUB_RELEASE_CHECKOUT:'false',FOIL_AD_PLATFORMS:'WEB',FOIL_AD_CONTACT:'qa@foil.test',
    DB_URL:'jdbc:postgresql://127.0.0.1:'+dbPort+'/foil_test',DB_USERNAME:'cardhub',DB_PASSWORD:password,
    SERVER_ADDRESS:'127.0.0.1',SERVER_PORT:'0',DB_POOL_MAX_SIZE:'20',PAYMENT_PROVIDER:'stub',SHIPMENT_PROVIDER:'stub'});
  app=spawn(java,['-Xmx768m','-jar',join('build','libs',jar[0])],{cwd,env,windowsHide:true});
  let log='',failure;
  app.on('error',e=>{failure=e});
  for (const stream of [app.stdout,app.stderr]) stream.on('data',chunk=>{log=(log+chunk).slice(-16000)});
  let port;
  for(let i=0;i<240 && !failure && app.exitCode===null;i++){
    await delay(500);
    port=log.match(/Tomcat started on port (\d+)/)?.[1];
    if(port) break;
  }
  if(!port) throw failure||Error('Local launch failed. '+log.slice(-1200).replaceAll(password,'***'));
  sql(`
    insert into advertisers(id,brand,company,contact_ciphertext,contact_key,website)
      values (gen_random_uuid(),'Test','Test','dummy','dummy','https://foil.test');
    insert into ad_creatives(id,media_type,pixels) values(gen_random_uuid(),'image/png',
      decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+cC1sAAAAASUVORK5CYII=','base64'));
    insert into ad_campaigns(id,advertiser_id,title,alternative,desktop_id,mobile_id,destination,platforms,
                             starts_at,ends_at,amount_krw,lifecycle,approved_version,payment,confirmed_at)
    select gen_random_uuid(),a.id,'Test','Ad',m.id,m.id,'https://foil.test',array['WEB'],
           now()-interval '1 minute',now()+interval '1 hour',10000,'APPROVED',1,'CONFIRMED',now()
    from advertisers a cross join ad_creatives m cross join generate_series(1,2);`);
  const check=spawn(process.execPath,['ops/local-read-check.mjs','http://127.0.0.1:'+port],
    {cwd,env,windowsHide:true,stdio:'inherit'});
  const [exit]=await once(check,'exit');
  const ready=script('review/worker-ready.sql');
  assert.equal(sql(ready,'-v','since=epoch'),'ready');
  assert.equal(sql(ready,'-v','since=epoch','-v','push=true'),'waiting');
  assert.equal(sql(script('production/monitor.sql')),'');
  assert.equal(sql(script('reconcile.sql')),'');
  assert.equal(sql('select sum(impressions),sum(clicks) from ad_daily_stats'),'1|1');
  assert.equal(sql('select count(*) from ad_deliveries group by campaign_id order by 1'),'200\n201');
  assert.equal(sql("begin; delete from worker_health where name='order-expiry';\n"+ready+"\nrollback;",
    '-v','since=epoch'),'waiting');
  assert.equal(exit,0,'One or more HTTP checks failed');
  console.log('Readiness, worker monitoring, rotation, event deduplication and reconciliation OK');
} finally {
  if(app?.pid && app.exitCode===null) app.kill();
  docker(['stop','--time','2',id]);
}
