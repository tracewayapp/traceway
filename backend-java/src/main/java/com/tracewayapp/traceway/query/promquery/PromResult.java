package com.tracewayapp.traceway.query.promquery;

import com.tracewayapp.traceway.query.promql.engine.QueryValue;
import java.time.Duration;
import java.util.List;

/** @param step the resolution the samples were read at, zero when as stored */
public record PromResult(QueryValue value, List<String> warnings, List<String> infos, Duration step) {}
