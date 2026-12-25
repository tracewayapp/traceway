package com.tracewayapp.traceway.services.sdkconfig.document;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** An on-demand capture as its clients are told of it. Rules cannot hold one; {@link RuleSet#evaluate} adds the active ones. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Capture(String id, String until, Double lookbackSeconds, List<String> signals, Boolean replay) {}
