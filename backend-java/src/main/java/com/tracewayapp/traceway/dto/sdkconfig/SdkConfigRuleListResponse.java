package com.tracewayapp.traceway.dto.sdkconfig;

import com.tracewayapp.traceway.models.sdkconfig.SdkConfigRule;
import java.util.List;

/** The rules of a project in the order they apply, and how often clients ask for them. */
public record SdkConfigRuleListResponse(List<SdkConfigRuleResponse> data, long heartbeatIntervalSeconds) {
    public static SdkConfigRuleListResponse of(List<SdkConfigRule> rules, long heartbeatSeconds) {
        return new SdkConfigRuleListResponse(rules.stream().map(SdkConfigRuleResponse::of).toList(), heartbeatSeconds);
    }
}
