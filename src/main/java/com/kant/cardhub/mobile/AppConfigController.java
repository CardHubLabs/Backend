package com.kant.cardhub.mobile;

import com.kant.cardhub.common.api.ApiResponse;
import com.kant.cardhub.operations.CheckoutPolicy;
import com.kant.cardhub.operations.ReviewMode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class AppConfigController {
    private final JdbcTemplate db;
    private final CheckoutPolicy checkout;
    private final ReviewMode mode;
    private final AppReleasePolicy releases;
    public enum Platform { IOS, ANDROID }
    public record Config(int minBuild,int recommendedBuild,String storeUrl,boolean maintenance,
                         boolean featuresEnabled,boolean testMode,boolean checkoutEnabled) {}

    @GetMapping("/api/v1/app-config")
    public ApiResponse<Config> config(@RequestParam Platform platform) {
        return ApiResponse.success(db.queryForObject("""
            select min_build,recommended_build,store_url,maintenance,(features_enabled and ?) from app_releases where platform=?
            """,(rs,n)->new Config(rs.getInt(1),rs.getInt(2),rs.getString(3),rs.getBoolean(4),rs.getBoolean(5),
                mode.active(),rs.getBoolean(5)&&!rs.getBoolean(4)&&!checkout.blocked()),releases.configured(platform.name()),platform.name()));
    }
}
