package com.kant.cardhub.mobile;

import com.kant.cardhub.common.error.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class AppReleasePolicy {
    private final JdbcTemplate db;
    private final org.springframework.core.env.Environment env;

    public boolean configured(String platform) {
        return ("IOS".equals(platform) || "ANDROID".equals(platform))
                && env.getProperty("CARDHUB_"+platform+"_ENABLED",Boolean.class,!env.matchesProfiles("prod"));
    }

    // The signed session identifies the platform. The build header only controls compatibility.
    public boolean allowed(String platform,String build) {
        if (!configured(platform) || build==null || !build.matches("[1-9][0-9]{0,9}")) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
            select exists(select from app_releases where platform=? and features_enabled
                         and not maintenance and min_build<=?)
            """,Boolean.class,platform,Long.parseLong(build)));
    }

    public void requireEnabled(String platform,String build) {
        if (!allowed(platform,build))
            throw new BusinessException(ErrorCode.CONFLICT,"앱 업데이트 또는 점검 상태를 확인해 주세요.");
    }
}
