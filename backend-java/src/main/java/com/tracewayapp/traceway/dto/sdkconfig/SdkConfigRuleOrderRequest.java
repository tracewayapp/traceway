package com.tracewayapp.traceway.dto.sdkconfig;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Every rule of the project in the order they are to apply. */
public record SdkConfigRuleOrderRequest(@Nullable List<@Nullable Long> ids) {}
