package com.tracewayapp.traceway.dto.sdkconfig;

import com.tracewayapp.traceway.json.RawJson;
import org.jspecify.annotations.Nullable;

/**
 * A rule to create or to save.
 *
 * @param expectedUpdatedAt the {@code updatedAt} of the version the edit started from, {@code ""} to save over any
 */
public record SdkConfigRuleRequest(String expectedUpdatedAt, String name, @Nullable Boolean enabled, @Nullable RawJson conditions,
        @Nullable RawJson settings) {}
