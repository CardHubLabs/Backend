import {writeFileSync,readFileSync} from 'node:fs';
import {join} from 'node:path';
import {pathToFileURL} from 'node:url';

// Never pass private signing keys, certificate chains or development fingerprints to this utility.
const paths = ['/app/login','/app/payment/success','/app/payment/fail','/app/orders/*','/app/listings/*','/app/notifications'];
export function associations({iosAppId,androidPackage,sha256}) {
  const files={};
  if (iosAppId!==undefined) {
    if (typeof iosAppId!=='string' || !/^[A-Z0-9]{10}\.[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+$/.test(iosAppId))
      throw Error('Invalid iOS application identifier');
    files['apple-app-site-association']={applinks:{apps:[],details:[{appID:iosAppId,paths}]}};
  }
  if (androidPackage!==undefined || sha256!==undefined) {
    if (typeof androidPackage!=='string' || !/^[a-zA-Z][a-zA-Z0-9_]*(?:\.[a-zA-Z][a-zA-Z0-9_]*)+$/.test(androidPackage) ||
        !Array.isArray(sha256) || !sha256.length ||
        sha256.some(s=>typeof s!=='string' || !/^(?:[0-9A-F]{2}:){31}[0-9A-F]{2}$/.test(s)))
      throw Error('Invalid Android application identifier or signing fingerprint');
    files['assetlinks.json']=[{relation:['delegate_permission/common.handle_all_urls'],
      target:{namespace:'android_app',package_name:androidPackage,sha256_cert_fingerprints:[...new Set(sha256)]}}];
  }
  if (!Object.keys(files).length) throw Error('At least one application is required');
  return files;
}

if(process.argv[1] && import.meta.url===pathToFileURL(process.argv[1]).href) {
  const files=associations(JSON.parse(readFileSync(process.argv[2],'utf8')));
  for(const [name,data] of Object.entries(files))
    writeFileSync(join(process.argv[3],name),JSON.stringify(data)+'\n',{mode:0o644});
}
