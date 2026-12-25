package com.tracewayapp.traceway.models.telemetry.search;

import java.util.Map;

/**
 * The samples of a range that are asked for.
 *
 * @param gauge the type measures a moment: it is averaged, never added up over time
 * @param labels the values these labels have to have
 * @param appVersion empty for every version
 * @param serverName empty for every server
 */
public record ProfileFilter(ProfileRange range, boolean gauge, Map<String, String> labels, String appVersion, String serverName) {}
