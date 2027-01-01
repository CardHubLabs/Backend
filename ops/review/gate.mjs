import { createServer } from "node:http";
import { createHash, randomBytes } from "node:crypto";
import { existsSync, readFileSync, renameSync, unlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const cookie = "__Host-foil_review";
const hash = value => createHash("sha256").update(value).digest("hex");
const code = () => randomBytes(32).toString("base64url");
const form = denied => '<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Foil 비공개 심사</title><main><h1>Foil 비공개 심사</h1><p>초대받은 분만 이용할 수 있습니다. 테스트 결제 전용입니다.</p>' +
  (denied ? "<p>코드가 만료되었거나 이미 사용되었습니다.</p>" : "") +
  '<form method="post" action="/__review"><label>심사용 초대 코드 <input required type="password" name="code" autocomplete="off"></label> <button>입장</button></form></main></html>';

export function issue(dir, hours) {
  if (!Number.isInteger(hours) || hours < 1 || hours > 168) throw Error("1~168시간을 지정하세요.");
  const invite = code();
  const id = hash(invite);
  writeFileSync(join(dir,id+".pending"),String(Date.now()+hours*3600000),{mode:0o600,flag:"wx"});
  return { id, invite };
}

const reviewerToken=invite=>hash(invite)+"."+createHash("sha256").update("review-browser:"+invite).digest("base64url");

// A reviewer uses separate cookie stores in the system browser and native HTTP client.
// A repeatable invite grants access only to the isolated review site. OAuth is still required.
export function examiner(dir,hours) {
  if (!Number.isInteger(hours) || hours<1 || hours>168) throw Error("1~168시간을 지정하세요.");
  const invite=code();
  const id=hash(invite);
  writeFileSync(join(dir,id+".examiner"),(Date.now()+hours*3600000)+" "+hash(reviewerToken(invite)),{mode:0o600,flag:"wx"});
  return {id,invite};
}

export function revoke(dir, id) {
  if (!/^[a-f0-9]{64}$/.test(id)) throw Error("잘못된 발급 ID");
  for (const ext of [".pending",".active",".examiner"]) {
    try { unlinkSync(join(dir,id+ext)); } catch(e) { if(e.code !== "ENOENT") throw e; }
  }
}

export function gate(dir, origin) {
  return createServer(async (req,res)=>{
    const end = (status,body="") => {
      res.writeHead(status,{"Content-Type":"text/html; charset=utf-8","Cache-Control":"no-store",
        "Content-Security-Policy":"default-src 'none'; frame-ancestors 'none'; form-action 'self'"});
      res.end(body);
    };
    try {
      if (req.url === "/check") {
        const token = (req.headers.cookie ?? "").split(/;\s*/).find(v=>v.startsWith(cookie+"="))?.slice(cookie.length+1);
        if (!token || !/^[a-f0-9]{64}\.[\w-]{43}$/.test(token)) return end(401);
        const file=join(dir,token.slice(0,64));
        const [expires,digest] = readFileSync(file+(existsSync(file+".examiner")?".examiner":".active"),"utf8").split(" ");
        return end(Number(expires)>Date.now() && digest===hash(token) ? 204 : 401);
      }
      if (req.url !== "/__review") return end(404);
      if (req.method === "GET") return end(200,form(false));
      if (req.method !== "POST" || req.headers.origin !== origin) return end(403);
      let body = "";
      for await (const part of req) {
        body += part;
        if (body.length>256) return end(413);
      }
      const invite = new URLSearchParams(body).get("code") ?? "";
      if (!/^[\w-]{43}$/.test(invite)) return end(401,form(true));
      const id = hash(invite);
      const active = join(dir,id+".active");
      const repeatable=existsSync(join(dir,id+".examiner"));
      if(!repeatable) renameSync(join(dir,id+".pending"),active);
      const expires=Number(readFileSync(repeatable?join(dir,id+".examiner"):active,"utf8").split(" ")[0]);
      const ttl = Math.floor((expires-Date.now())/1000);
      if (!Number.isFinite(ttl) || ttl <= 0) return end(401,form(true));
      const token = repeatable ? reviewerToken(invite) : id+"."+code();
      if(!repeatable) writeFileSync(active,expires+" "+hash(token),{flag:"r+"});
      res.setHeader("Set-Cookie",cookie+"="+token+"; Path=/; Max-Age="+ttl+"; Secure; HttpOnly; SameSite=Lax");
      res.setHeader("Location","/");
      end(303);
    } catch { end(401,req.url==="/check" ? "" : form(true)); }
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const dir = "/invites";
  const [, ,cmd,arg] = process.argv;
  if(cmd==="issue") console.log(issue(dir,Number(arg)));
  else if(cmd==="examiner") console.log(examiner(dir,Number(arg)));
  else if(cmd==="revoke") revoke(dir,arg);
  else if(cmd==="serve" && process.env.REVIEW_HOST) gate(dir,"https://"+process.env.REVIEW_HOST).listen(8800);
  else throw Error("serve | issue <hours> | revoke <id>");
}
