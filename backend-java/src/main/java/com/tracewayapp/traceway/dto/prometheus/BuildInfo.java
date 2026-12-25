package com.tracewayapp.traceway.dto.prometheus;

/** The version a data source introduces itself with. Grafana decides by it which features to offer. */
public record BuildInfo(String branch, String buildDate, String buildUser, String goVersion, String revision, String version) {
    /** @param runtime what the server runs on */
    public static BuildInfo of(String version, String runtime) {
        return new BuildInfo("", "", "", runtime, "traceway", version);
    }
}
