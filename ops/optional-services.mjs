// Whitelist every optional deployment field before writing raw Compose env files.
export const optionalKeys = ['PSA_API_TOKEN','FOIL_AD_PLATFORMS','FOIL_AD_CONTACT','FOIL_EVIDENCE_RETENTION_DAYS'];

export function validateOptions(c) {
  const errors=[];
  const validate=(key,pattern)=>{
    if (c[key]!==undefined && (typeof c[key]!=='string' || /[\x00-\x1f\x7f]/.test(c[key])
        || c[key]!=='' && !pattern.test(c[key]))) errors.push(key);
  };
  validate('PSA_API_TOKEN',/^[a-zA-Z0-9._~+\/=-]{12,4096}$/);
  validate('FOIL_AD_PLATFORMS',/^(WEB|MOBILE_WEB|IOS|ANDROID)(,(WEB|MOBILE_WEB|IOS|ANDROID)){0,3}$/);
  validate('FOIL_AD_CONTACT',/^[\w.+-]{1,64}@[\w.-]+\.[a-z]{2,63}$/i);
  validate('FOIL_EVIDENCE_RETENTION_DAYS',/^(0|[1-9]\d{0,3})$/);
  if (c.FOIL_AD_PLATFORMS && !c.FOIL_AD_CONTACT) errors.push('FOIL_AD_CONTACT');
  return errors;
}

export function apiOptions(c) {
  return {PSA_LOOKUP_ENABLED:Boolean(c.PSA_API_TOKEN),FOIL_AD_PLATFORMS:c.FOIL_AD_PLATFORMS||'',
    FOIL_AD_CONTACT:c.FOIL_AD_CONTACT||'',FOIL_EVIDENCE_RETENTION_DAYS:c.FOIL_EVIDENCE_RETENTION_DAYS||'0'};
}
