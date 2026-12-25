package com.tracewayapp.traceway.dto.oncall;

import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The issues whose unresolved pages to count. */
public record IssuePagesRequest(@NotNull List<@Nullable String> hashes) {}
