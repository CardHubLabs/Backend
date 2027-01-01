CREATE TABLE app_releases (
    platform varchar(12) PRIMARY KEY CHECK (platform IN ('IOS','ANDROID')),
    min_build integer NOT NULL CHECK(min_build>0),
    recommended_build integer NOT NULL CHECK(recommended_build>=min_build),
    store_url text CHECK (store_url LIKE 'https://apps.apple.com/%' OR store_url LIKE 'https://play.google.com/%'),
    maintenance boolean NOT NULL DEFAULT false,
    features_enabled boolean NOT NULL DEFAULT false,
    CHECK (NOT features_enabled OR store_url IS NOT NULL)
);
INSERT INTO app_releases(platform,min_build,recommended_build) VALUES ('IOS',1,1),('ANDROID',1,1);
