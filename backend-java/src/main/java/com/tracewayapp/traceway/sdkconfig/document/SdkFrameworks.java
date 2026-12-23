package com.tracewayapp.traceway.sdkconfig.document;

import java.util.Set;

/** The projects whose SDK takes remote settings over OpAMP, the ones the dashboard shows Data Collection for. */
public final class SdkFrameworks {
    private static final Set<String> SUPPORTED =
            Set.of("flutter", "ios", "android", "react-native", "react", "svelte", "vuejs", "jquery");

    private SdkFrameworks() {}

    public static boolean isSupported(String framework) {
        return SUPPORTED.contains(framework);
    }
}
