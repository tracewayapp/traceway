package com.tracewayapp.traceway.dto.oncall;

/** How many pages were resolved, and how many issues archived. */
public record ResolvedPagesResponse(int archivedIssues, int resolved) {}
