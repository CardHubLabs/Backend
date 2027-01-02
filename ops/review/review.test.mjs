import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { execFileSync } from "node:child_process";
import { template, problems, render } from "./check.mjs";
import { gate, issue, examiner, revoke } from "./gate.mjs";

function fixture() {
  const c = structuredClone(template);
  for(const name of Object.keys(c)) if (c[name]==="") c[name] = "dummy-" + name;
  return { ...c, PSA_API_TOKEN:"",FOIL_AD_PLATFORMS:"",FOIL_AD_CONTACT:"",REVIEW_HOST:"preview.foil.invalidkr", SUPPORT_EMAIL:"qa@foil.invalidkr",
    DB_PASSWORD:"test-only-password-for-check", JWT_SECRET:"local-only-".repeat(4),
    TOSS_CLIENT_KEY:"test_ck_localtestvalue", TOSS_SECRET_KEY:"test_sk_onlylocalvalue", TOSS_SECURITY_KEY:"a".repeat(64),
    KMS_KEY_ID:"arn:aws:kms:ap-northeast-2:000000000000:key/00000000-0000-0000-0000-000000000000",
    CDN_DOMAIN:"doffline.cloudfront.net", S3_BUCKET:"foil-review-check",
    RDS_ENDPOINT:"offline.cluster.ap-northeast-2.rds.amazonaws.com" };
}

test("reject incomplete, unsafe or examiner configs, including arbitrary environment injection",()=>{
  assert.ok(problems(template).length>10);
  const c=fixture();
  assert.deepEqual(problems(c),[]);
  for (const [key,value] of Object.entries({TOSS_CLIENT_KEY:"live_ck_abcdefghijklm",TOSS_SECRET_KEY:"live_sk_abcdefghijklm",
    TOSS_SECURITY_KEY:"",DB_PASSWORD:"a".repeat(24)+"\nSPRING_PROFILES_ACTIVE=prod",
    RDS_ENDPOINT:"db.test.us-east-1.rds.amazonaws.com",TEST_CHECKOUT:"true",REVIEW_HOST:"https://localhost"})) {
    assert.ok(problems({...c,[key]:value}).includes(key));
  }
  assert.throws(()=>render({...c,CARDHUB_PG_APPROVED:true}));
  assert.ok(problems({...c,AUDIENCE:"examiner",TEST_CHECKOUT:true}).includes("OPERATOR.name"));
  assert.throws(()=>render({...c,MOBILE:{SPRING_PROFILES_ACTIVE:"prod"}}));
  assert.throws(()=>render({...c,MOBILE:{APPLE_KEY_ID:"incomplete"}}));
  const files=render(c);
  for(const key of Object.keys(c).filter(k=>/SECRET|PASSWORD|SECURITY_KEY/.test(k))) {
    assert.equal(files["public.env"].includes(c[key]),false);
    assert.ok(files["app.env"].includes(c[key]));
  }
  assert.match(files["db.env"],/sslmode=verify-full/);
  assert.doesNotMatch(files["db.env"],/TOSS|JWT|CLIENT/);
  const password = "test-password-with-a:slash\\in-it";
  assert.ok(render({...c,DB_PASSWORD:password})["db.pgpass"].endsWith("test-password-with-a\\:slash\\\\in-it\n"));
});

test("gate requires an unexpired one-use invite, same origin and revocable cookie",async t=>{
  const dir=mkdtempSync(join(tmpdir(),"foil-invites-"));
  const origin="https://review.foil.invalidkr";
  const server=gate(dir,origin);
  await new Promise(resolve=>server.listen(0,"127.0.0.1",resolve));
  t.after(()=>{ server.close(); rmSync(dir,{recursive:true,force:true}); });
  const url="http://127.0.0.1:"+server.address().port;
  const check=cookie=>fetch(url+"/check",{headers:{cookie}});
  const enter=(code,from=origin)=>fetch(url+"/__review",{method:"POST",headers:{origin:from},body:new URLSearchParams({code}),redirect:"manual"});
  assert.equal((await check("")).status,401);
  assert.throws(()=>issue(dir,169));
  const {id,invite}=issue(dir,2);
  assert.equal((await enter(invite,"https://elsewhere.invalid")).status,403);
  const result=await enter(invite);
  assert.equal(result.status,303);
  const header=result.headers.get("set-cookie");
  assert.match(header,/Secure; HttpOnly; SameSite=Lax/);
  const cookie=header.split(";")[0];
  assert.equal((await enter(invite)).status,401);
  assert.equal((await check(cookie)).status,204);
  revoke(dir,id);
  assert.equal((await check(cookie)).status,401);
  const repeat=examiner(dir,2);
  const browser=await enter(repeat.invite);
  const app=await enter(repeat.invite);
  for (const response of [browser,app]) {
    const identity=response.headers.get("set-cookie").split(";")[0];
    assert.equal(identity.includes(repeat.invite),false);
    assert.equal((await check(identity)).status,204);
  }
  revoke(dir,repeat.id);
  assert.equal((await check(browser.headers.get("set-cookie").split(";")[0])).status,401);
  assert.equal((await enter(repeat.invite)).status,401);
  const old=issue(dir,1);
  writeFileSync(join(dir,old.id+".pending"),"1");
  assert.equal((await enter(old.invite)).status,401);
});

test("compose resolves with only the TLS listener published", {skip:process.env.CHECK_COMPOSE!=="1"},t=>{
  const dir=mkdtempSync(join(tmpdir(),"foil-compose-"));
  t.after(()=>rmSync(dir,{recursive:true,force:true}));
  for(const [name,data] of Object.entries(render({...fixture(),PSA_API_TOKEN:"sample-only-token"}))) writeFileSync(join(dir,name),data);
  const compose=JSON.parse(execFileSync("docker",["compose","--env-file",join(dir,"public.env"),"--profile","migration","config","--format","json"],{
    cwd:new URL(".",import.meta.url),env:{...process.env,CONFIG_DIR:dir,RELEASE:"localcheck"},encoding:"utf8"}));
  const s=compose.services;
  assert.deepEqual(Object.values(s).flatMap(service=>service.ports??[]).map(p=>String(p.published)),["443"]);
  assert.equal(s.api.environment.SPRING_PROFILES_ACTIVE,"review,oauth");
  assert.equal(s.api.environment.PSA_LOOKUP_ENABLED,"true");
  assert.equal(s.worker.environment.PSA_API_TOKEN,"sample-only-token");
  assert.doesNotMatch(JSON.stringify([s.api,s.frontend,s.edge,s.migrate]),/sample-only-token/);
  assert.equal(s.worker.environment.CARDHUB_WORKER_ENABLED,"true");
  assert.equal(s.migrate.environment.CARDHUB_MIGRATE_ONLY,"true");
  assert.equal(s.api.environment.TOSS_SECRET_KEY,fixture().TOSS_SECRET_KEY);
  assert.equal(s.frontend.environment.TOSS_SECRET_KEY,undefined);
  assert.doesNotMatch(JSON.stringify(s.frontend),/GOOGLE_CLIENT|JWT_SECRET|DB_PASSWORD|TOSS_SECURITY_KEY/);
});
