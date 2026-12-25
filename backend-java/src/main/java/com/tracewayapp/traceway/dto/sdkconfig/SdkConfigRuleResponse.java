package com.tracewayapp.traceway.dto.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.sdkconfig.SdkConfigRule;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A rule: the settings of the clients its conditions match. */
public record SdkConfigRuleResponse(long id, UUID projectId, String name, int position, boolean enabled, RawJson conditions,
        RawJson settings, @Nullable Integer createdBy, Instant createdAt, Instant updatedAt) {
    public static SdkConfigRuleResponse of(SdkConfigRule rule) {
        return new SdkConfigRuleResponse(rule.id(), rule.projectId(), rule.name(), rule.position(), rule.enabled(),
                rule.conditions(), rule.settings(), rule.createdBy(), rule.createdAt(), rule.updatedAt());
    }
}
