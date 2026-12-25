package com.tracewayapp.traceway.services.sdkconfig;

import java.util.Set;

/** The projects whose SDK takes remote collection settings, as the dashboard's Data Collection page lists them. */
public final class SdkFrameworks {
    private static final Set<String> BROWSER = Set.of("react", "svelte", "vuejs", "jquery");
    private static final Set<String> APP = Set.of("flutter", "ios", "android", "react-native");

    private SdkFrameworks() {}

    public static boolean supportsRemoteConfig(String framework) {
        return BROWSER.contains(framework) || APP.contains(framework);
    }
}
