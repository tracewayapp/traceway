package com.tracewayapp.traceway.dto.sdkconfig;

import java.util.Map;
import org.jspecify.annotations.Nullable;

/** A client to preview the configuration of; {@code instanceUid} is {@code ""} for one without a stored identity. */
public record SdkConfigPreviewRequest(@Nullable Map<String, @Nullable String> attributes, String instanceUid) {}
