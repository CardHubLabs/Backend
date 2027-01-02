import {readFileSync,writeFileSync} from 'node:fs';
import {join} from 'node:path';
import {isIPv4} from 'node:net';
import {pathToFileURL} from 'node:url';
import {createPrivateKey} from 'node:crypto';

import {apiOptions,optionalKeys,validateOptions} from '../optional-services.mjs';
export const template=JSON.parse(readFileSync(new URL('config.example.json',import.meta.url)));
export function render(c,open=false) {
  const requireField=(value,key)=>{ if(!value) throw Error(key); };
  requireField(c && Object.keys(c).every(k=>Object.hasOwn(template,k)),'unexpected field');
  const required = new Set(['CARDHUB_PG_APPROVED','CARDHUB_MANUAL_SETTLEMENT_APPROVED',
    'CARDHUB_OFFERS_VERIFIED','CARDHUB_AGE_POLICY_VERIFIED','CARDHUB_IDENTITY_VERIFIED']);
  if (c.CARDHUB_BUSINESS_ENABLED)
    for (const key of ['CARDHUB_BUSINESS_POLICY_VERIFIED','CARDHUB_PARTIAL_REFUND_VERIFIED',
        'CARDHUB_RETURN_CALENDAR_VERIFIED']) required.add(key);
  const apple = c.CARDHUB_IOS_ENABLED || Object.keys(c).some(k=>k.startsWith('APPLE_') && c[k]);
  const errors=validateOptions(c);
  requireField(!errors.length,errors[0]);
  for(const [k,base] of Object.entries(template)) {
    if (optionalKeys.includes(k) || (k.startsWith('APPLE_') && !apple)
        || (k==='FCM_PROJECT_ID' && !c.CARDHUB_PUSH_ENABLED && !c[k])) continue;
    const v=c[k];
    if(typeof base==='boolean') {
      requireField(typeof v==='boolean' && (!open || !required.has(k) || v===true),k);
    } else requireField(typeof v==='string' && !!v.trim() && v.trim()===v &&
      !/[\x00-\x1f\x7f]|example\.|\.invalid\b|localhost|change[-_]?me|placeholder/i.test(v),k);
  }
  requireField(/^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/.test(c.PUBLIC_HOST),'PUBLIC_HOST');
  requireField(isIPv4(c.ADMIN_CIDR.split('/')[0]) && /^[\d.]+\/32$/.test(c.ADMIN_CIDR),'ADMIN_CIDR');
  requireField(/^d[a-z0-9]+\.cloudfront\.net$/.test(c.CDN_DOMAIN),'CDN_DOMAIN');
  requireField(/^arn:aws:kms:ap-northeast-2:\d{12}:key\/[a-f0-9-]{36}$/.test(c.KMS_KEY_ID),'KMS_KEY_ID');
  requireField(c.S3_BUCKET==='foil-production-'+c.KMS_KEY_ID.split(':')[4]+'-ap-northeast-2','S3_BUCKET');
  requireField(/^[a-z0-9-]+\.[a-z0-9-]+\.ap-northeast-2\.rds\.amazonaws\.com$/.test(c.RDS_ENDPOINT),'RDS_ENDPOINT');
  requireField(c.DB_PASSWORD!==c.MIGRATION_PASSWORD && Math.min(c.DB_PASSWORD.length,c.MIGRATION_PASSWORD.length)>=20,'DB credentials');
  requireField(c.JWT_SECRET.length>=32,'JWT_SECRET');
  requireField(/^live_sk_[a-zA-Z0-9_-]{12,}$/.test(c.TOSS_SECRET_KEY) && /^[a-fA-F0-9]{64}$/.test(c.TOSS_SECURITY_KEY),'TOSS');
  if(c.FCM_PROJECT_ID || c.CARDHUB_PUSH_ENABLED) requireField(/^[a-z][a-z0-9-]{4,28}[a-z0-9]$/.test(c.FCM_PROJECT_ID),'FCM_PROJECT_ID');
  if (apple) {
    requireField(/^[A-Z0-9]{10}$/.test(c.APPLE_TEAM_ID) && /^[A-Z0-9]{10}$/.test(c.APPLE_KEY_ID) &&
        /^[A-Za-z0-9.-]+$/.test(c.APPLE_CLIENT_ID),'Apple identifiers');
    let ec;
    try { ec=createPrivateKey({key:Buffer.from(c.APPLE_PRIVATE_KEY_BASE64,'base64'),format:'der',type:'pkcs8'}); }
    catch { throw Error('APPLE_PRIVATE_KEY_BASE64'); }
    requireField(ec.asymmetricKeyDetails?.namedCurve==='prime256v1','Apple signing curve');
  }
  const {PUBLIC_HOST,CDN_DOMAIN,ADMIN_CIDR,RDS_ENDPOINT,MIGRATION_PASSWORD,PSA_API_TOKEN,...app}=c;
  const origin='https://'+PUBLIC_HOST;
  const DB_URL='jdbc:postgresql://'+RDS_ENDPOINT+':5432/foil_prod?sslmode=verify-full&sslrootcert=/etc/rds.pem';
  const lines=values=>Object.entries(values).map(([k,v])=>k+'='+v+'\n').join('');
  return {
    'public.env':lines({PUBLIC_HOST,CDN_DOMAIN,ADMIN_CIDR}),
    'db.env':lines({DB_URL,DB_USERNAME:'foil_migrator',DB_PASSWORD:MIGRATION_PASSWORD}),
    'worker.env':lines({PSA_API_TOKEN:PSA_API_TOKEN||''}),
    'app.env':lines({...app,...apiOptions(c),DB_URL,DB_USERNAME:'foil_app',CORS_ALLOWED_ORIGINS:origin,
      OAUTH_SUCCESS_URL:origin+'/auth/callback',CLOUDFRONT_BASE_URL:origin+'/media',
      CARDHUB_CHECKOUT_ENABLED:open,GOOGLE_APPLICATION_CREDENTIALS:'/etc/foil/push/service-account.json'}),
    'db.pgpass':RDS_ENDPOINT+':5432:foil_prod:foil_app:'+c.DB_PASSWORD.replace(/[\\:]/g,'\\$&')+'\n'
  };
}

if(process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  try {
    const config=JSON.parse(readFileSync(0,'utf8'));
    const files=render(config,process.argv[3]==='open');
    for (const [name,data] of Object.entries(files))
      writeFileSync(join(process.argv[2],name),data,{mode:0o600,flag:'wx'});
  } catch(error) {
    console.error('Production configuration failed',error instanceof SyntaxError?'JSON':error.message);
    process.exitCode=1;
  }
}
