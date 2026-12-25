package com.tracewayapp.traceway.config;

/**
 * Where recordings, symbols, screenshots and profiles are kept.
 *
 * @param type         {@code local} or {@code s3}
 * @param path         the directory of local files
 * @param keepProfiles whether the original of an uploaded profile is kept
 */
public record FileSettings(String type, String path, S3 s3, boolean keepProfiles) {
    /** @param endpoint of a service that is compatible with S3, {@code ""} for S3 itself */
    public record S3(String bucket, String region, String accessKey, String secretKey, String endpoint) {}

    static FileSettings of(Variables env) {
        return new FileSettings(
                env.text("STORAGE_TYPE", "local"),
                env.text("STORAGE_PATH", "./storage"),
                new S3(env.text("S3_BUCKET"), env.text("S3_REGION"), env.text("S3_ACCESS_KEY"), env.text("S3_SECRET_KEY"),
                        env.text("S3_ENDPOINT")),
                env.isOn("PROFILE_ARCHIVE_RAW"));
    }

    public boolean areLocal() {
        return type.equals("local");
    }
}
