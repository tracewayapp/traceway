package com.tracewayapp.traceway.dto.overview;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.dto.oncall.OncallPageResponse;

/** An on-call page with its project. */
public record OverviewPageResponse(@JsonUnwrapped OncallPageResponse page, String projectName) {}
