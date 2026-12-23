package com.tracewayapp.traceway.queries.logquery;

import java.util.List;

/** The {@code by} or {@code without} clause of a range aggregation. */
record Grouping(boolean without, List<String> labels) {}
