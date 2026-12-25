package com.tracewayapp.traceway.dto.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;
import java.util.List;

/** What a client gets, and the rules and captures it comes from. */
public record SdkConfigPreviewResponse(String configHash, long heartbeatIntervalSeconds, List<String> matchedCaptures,
        List<MatchedRule> matchedRules, RawJson settings) {
    public record MatchedRule(long id, String name) {}
}
