import test from 'node:test';
import assert from 'node:assert/strict';
import {generateKeyPairSync} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import {mkdtempSync,rmSync,writeFileSync,readFileSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {template,render} from './check.mjs';
import {associations} from '../mobile-links.mjs';

const {privateKey}=generateKeyPairSync('ec',{namedCurve:'prime256v1'});
function fixture() {
  const f=structuredClone(template);
  for(const key in f) if(f[key]==='') f[key]='local-'+key;
  return {...f,PUBLIC_HOST:'service.foil.test',ADMIN_CIDR:'192.0.2.88/32',
    RDS_ENDPOINT:'prod.local.ap-northeast-2.rds.amazonaws.com',DB_PASSWORD:'test-db-only-value1!'.repeat(2),
    MIGRATION_PASSWORD:'test-db-only-value2!'.repeat(2),JWT_SECRET:'local-only-value-'.repeat(3),
    KMS_KEY_ID:'arn:aws:kms:ap-northeast-2:000000000000:key/00000000-0000-0000-0000-000000000000',
    S3_BUCKET:'foil-production-000000000000-ap-northeast-2',CDN_DOMAIN:'dtest.cloudfront.net',
    TOSS_SECRET_KEY:'live_sk_'+'dummy'.repeat(4),TOSS_SECURITY_KEY:'a'.repeat(64),
    FCM_PROJECT_ID:'foil-test-only',APPLE_CLIENT_ID:'test.foil.web',APPLE_TEAM_ID:'TEAM123456',APPLE_KEY_ID:'TEST123456',
    APPLE_PRIVATE_KEY_BASE64:privateKey.export({type:'pkcs8',format:'der'}).toString('base64')};
}

test('production keeps checkout closed and app, database and public credentials separate',()=>{
  const c=fixture();
  assert.throws(()=>render(template));
  assert.throws(()=>render(c,true));
  for(const [key,value] of Object.entries({TOSS_SECRET_KEY:'test_sk_fakevalue',DB_PASSWORD:'a'.repeat(32)+'\nOVERRIDE=1',
      ADMIN_CIDR:'0.0.0.0/0',S3_BUCKET:'foil-review-000000000000-ap-northeast-2',APPLE_PRIVATE_KEY_BASE64:'bad',
      RDS_ENDPOINT:'prod.local.ap-southeast-2.rds.amazonaws.com',SPRING_PROFILES_ACTIVE:'review'}))
    assert.throws(()=>render({...c,[key]:value}));
  const files=render(c);
  assert.doesNotMatch(files['public.env'],/JWT|TOSS|DB_|APPLE|PASSWORD|SECRET/);
  assert.doesNotMatch(files['db.env'],/JWT|TOSS|APPLE|foil_review/);
  assert.match(files['db.env'],/DB_USERNAME=foil_migrator/);
  assert.match(files['app.env'],/CARDHUB_CHECKOUT_ENABLED=false/);
  assert.equal(files['app.env'].includes(c.MIGRATION_PASSWORD),false);
  for(const key of Object.keys(c)) if(typeof c[key]==='boolean') c[key]=true;
  assert.match(render(c,true)['app.env'],/CARDHUB_CHECKOUT_ENABLED=true/);
});

test('only named applications and explicit handoff paths are associated',()=>{
  const input={iosAppId:'ABCDE12345.kr.foil.mobile',androidPackage:'kr.foil.mobile',sha256:[Array(32).fill('AA').join(':')]};
  const links=associations(input);
  assert.deepEqual(links['assetlinks.json'][0].target.sha256_cert_fingerprints,input.sha256);
  assert.ok(links['apple-app-site-association'].applinks.details[0].paths.includes('/app/login'));
  assert.throws(()=>associations({...input,iosAppId:'*'}));
  assert.throws(()=>associations({...input,sha256:['debug']}));
  const template=readFileSync(new URL('nginx.conf.template',import.meta.url),'utf8');
  assert.doesNotMatch(template,/gate:|__review|REVIEW_HOST/);
  assert.match(template,/deny all;/);
});

test('production compose publishes HTTPS only, splits the worker and never builds the website',{skip:process.env.CHECK_COMPOSE!=='1'},t=>{
  const dir=mkdtempSync(join(tmpdir(),'foil-prod-'));
  t.after(()=>rmSync(dir,{recursive:true,force:true}));
  for(const [name,data] of Object.entries(render(fixture()))) writeFileSync(join(dir,name),data);
  const digest='@sha256:'+'0'.repeat(64);
  const compose=JSON.parse(execFileSync('docker',['compose','--env-file',join(dir,'public.env'),'--profile','migration','config','--format','json'],{
    cwd:new URL('.',import.meta.url),env:{...process.env,CONFIG_DIR:dir,API_IMAGE:'api'+digest,
    WEB_IMAGE:'web'+digest,EDGE_IMAGE:'nginx'+digest},encoding:'utf8'}));
  const s=compose.services;
  assert.deepEqual(Object.values(s).flatMap(t=>t.ports??[]).map(p=>String(p.published)),['443']);
  assert.equal(s.migrate.environment.DB_USERNAME,'foil_migrator');
  assert.equal(s.api.environment.DB_USERNAME,'foil_app');
  assert.equal(s.api.environment.SPRING_PROFILES_ACTIVE,'prod,oauth');
  assert.equal(s.api.environment.CARDHUB_WORKER_ENABLED,'false');
  assert.equal(s.worker.environment.CARDHUB_WORKER_ENABLED,'true');
  assert.equal(s.worker.environment.CARDHUB_CHECKOUT_ENABLED,'false');
  assert.equal(s.frontend.build,undefined);
  assert.doesNotMatch(JSON.stringify([s.frontend,s.edge]),/JWT|DB_PASSWORD|TOSS|APPLE_PRIVATE_KEY/);
});
