package com.tracewayapp.traceway.dto.oncall;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** The pages to resolve together, and whether to archive the issues they were opened for. */
public record ResolvePagesRequest(@Nullable List<@Nullable Long> ids, boolean archiveIssues) {}
