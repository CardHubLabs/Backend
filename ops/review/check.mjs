import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

import {apiOptions,optionalKeys,validateOptions} from '../optional-services.mjs';
export const template = JSON.parse(readFileSync(new URL("./config.example.json", import.meta.url)));
const domain = /^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;
const present = value => typeof value === "string" && !!value.trim() && value === value.trim()
  && !/[\x00-\x1f\x7f]|example\.(com|net|org|kr)|\.invalid\b|\.test\b|change[-_]?me|replace[-_]?with|placeholder|x{5}|입력필요/i.test(value);

export function problems(c) {
  if (!c || typeof c !== "object" || Array.isArray(c)) return ["JSON"];
  const bad = new Set(validateOptions(c));
  const check = (key, condition) => { if (!condition) bad.add(key); };
  check("허용하지 않는 설정", Object.keys(c).every(k => Object.hasOwn(template,k) || k==="MOBILE"));
  if (c.MOBILE !== undefined) {
    const m=c.MOBILE;
    check("MOBILE",m && Object.keys(m).every(k=>["APPLE_CLIENT_ID","APPLE_TEAM_ID","APPLE_KEY_ID","APPLE_PRIVATE_KEY_BASE64","FCM_PROJECT_ID"].includes(k) && present(m[k])));
    if (Object.keys(m??{}).some(k=>k.startsWith("APPLE_")))
      for(const k of ["APPLE_CLIENT_ID","APPLE_TEAM_ID","APPLE_KEY_ID","APPLE_PRIVATE_KEY_BASE64"]) check(k,present(m[k]));
  }
  for (const k of Object.keys(template)) {
    if (!optionalKeys.includes(k) && typeof template[k] === "string") check(k, present(c[k]));
  }
  check("AUDIENCE", ["internal", "examiner"].includes(c.AUDIENCE));
  check("TEST_CHECKOUT", typeof c.TEST_CHECKOUT === "boolean" && (c.AUDIENCE !== "examiner" || c.TEST_CHECKOUT));
  check("REVIEW_HOST", domain.test(c.REVIEW_HOST) && !c.REVIEW_HOST?.endsWith?.(".localhost"));
  check("SUPPORT_EMAIL", /^[\w.+-]+@[\w.-]+$/.test(c.SUPPORT_EMAIL) && domain.test(c.SUPPORT_EMAIL.split("@")[1]));
  check("RDS_ENDPOINT", /^[a-z0-9-]+\.[a-z0-9-]+\.ap-northeast-2\.rds\.amazonaws\.com$/.test(c.RDS_ENDPOINT));
  check("DB_USERNAME", c.DB_USERNAME === "foil_app");
  check("DB_PASSWORD", c.DB_PASSWORD?.length >= 20);
  check("JWT_SECRET", c.JWT_SECRET?.length >= 32);
  check("S3_BUCKET", /^foil-review-[a-z0-9-]{3,48}$/.test(c.S3_BUCKET));
  check("KMS_KEY_ID", /^arn:aws:kms:ap-northeast-2:\d{12}:key\/[0-9a-f-]{36}$/.test(c.KMS_KEY_ID));
  check("CDN_DOMAIN", /^d[a-z0-9]+\.cloudfront\.net$/.test(c.CDN_DOMAIN));
  check("TOSS_CLIENT_KEY", /^test_ck_[A-Za-z0-9_-]{12,}$/.test(c.TOSS_CLIENT_KEY));
  check("TOSS_SECRET_KEY", /^test_sk_[A-Za-z0-9_-]{12,}$/.test(c.TOSS_SECRET_KEY));
  check("TOSS_SECURITY_KEY", /^[0-9A-Fa-f]{64}$/.test(c.TOSS_SECURITY_KEY));
  const op = c.OPERATOR;
  check("OPERATOR", !!op && Object.keys(op).every(k => Object.hasOwn(template.OPERATOR,k)));
  for (const key of Object.keys(template.OPERATOR)) {
    const value = op?.[key];
    check("OPERATOR." + key, (c.AUDIENCE === "internal" && value === "") ||
      (present(value) && value.length <= 200 &&
       (key !== "registration" || /^\d{3}-?\d{2}-?\d{5}$/.test(value))));
  }
  return [...bad];
}

// Keep the build environment and backend credentials separate. Never evaluate input as shell code.
export function render(c) {
  if (problems(c).length) throw Error("설정을 확인하세요.");
  const origin = "https://" + c.REVIEW_HOST;
  const db = {
    DB_URL: "jdbc:postgresql://" + c.RDS_ENDPOINT + ":5432/foil_review?sslmode=verify-full&sslrootcert=/etc/rds.pem",
    DB_USERNAME: c.DB_USERNAME, DB_PASSWORD: c.DB_PASSWORD
  };
  const app = {
    ...db, AWS_REGION:"ap-northeast-2", CORS_ALLOWED_ORIGINS:origin, OAUTH_SUCCESS_URL:origin + "/auth/callback",
    CLOUDFRONT_BASE_URL:origin + "/media", CARDHUB_REVIEW_CHECKOUT_ENABLED:c.TEST_CHECKOUT
  };
  for (const key of Object.keys(template)) {
    if (/^(JWT_SECRET|S3_BUCKET|KMS_KEY_ID|TOSS_(SECRET|SECURITY)_KEY|(KAKAO|NAVER|GOOGLE)_CLIENT_(ID|SECRET))$/.test(key)) app[key] = c[key];
  }
  for (const [key,value] of Object.entries(c.MOBILE??{})) app[key]=value;
  if (app.FCM_PROJECT_ID) {
    app.CARDHUB_PUSH_ENABLED=true;
    app.GOOGLE_APPLICATION_CREDENTIALS="/etc/foil/push/service-account.json";
  }
  const pub = {
    REVIEW_HOST:c.REVIEW_HOST, SUPPORT_EMAIL:c.SUPPORT_EMAIL, CDN_DOMAIN:c.CDN_DOMAIN,
    UPLOAD_ORIGIN:"https://" + c.S3_BUCKET + ".s3.ap-northeast-2.amazonaws.com",
    TOSS_CLIENT_KEY:c.TOSS_CLIENT_KEY, OPERATOR_PUBLIC:Buffer.from(JSON.stringify(c.OPERATOR)).toString("base64url")
  };
  const lines = v => Object.entries(v).map(([k,value])=>k+"="+value+"\n").join("");
  const pass = c.DB_PASSWORD.replace(/[\\:]/g,"\\$&");
  return { "app.env":lines({...app,...apiOptions(c)}), "worker.env":lines({PSA_API_TOKEN:c.PSA_API_TOKEN||""}), "db.env":lines(db), "public.env":lines(pub),
    "db.pgpass":c.RDS_ENDPOINT+":5432:foil_review:foil_app:"+pass+"\n" };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const cfg = JSON.parse(readFileSync(process.argv[2] === "-" ? 0 : process.argv[2], "utf8").replace(/^\uFEFF/, ""));
    const errors = problems(cfg);
    if (errors.length) {
      console.error("입력 또는 수정이 필요한 항목\n" + errors.join("\n"));
      process.exitCode = 1;
    } else {
      if (process.argv[3]) {
        for (const [name,data] of Object.entries(render(cfg))) writeFileSync(join(process.argv[3],name),data,{mode:0o600,flag:"wx"});
      }
      console.log("심사용 설정 형식 확인 완료");
    }
  } catch {
    console.error("입력 JSON 또는 쓰기 전용의 새 출력 경로를 확인하세요.");
    process.exitCode = 1;
  }
}
