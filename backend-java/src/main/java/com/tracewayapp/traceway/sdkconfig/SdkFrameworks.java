package com.tracewayapp.traceway.sdkconfig;

import java.util.Set;

/** The projects whose SDK takes remote collection settings, as the dashboard's Data Collection page lists them. */
public final class SdkFrameworks {
    private static final Set<String> BROWSER = Set.of("react", "svelte", "vuejs", "jquery");
    private static final Set<String> APP = Set.of("flutter", "ios", "android", "react-native");

    private SdkFrameworks() {}

    /** Projects instrumented by the OpenTelemetry browser SDK. */
    public static boolean isBrowser(String framework) {
        return BROWSER.contains(framework);
    }

    public static boolean supportsRemoteConfig(String framework) {
        return BROWSER.contains(framework) || APP.contains(framework);
    }
}
