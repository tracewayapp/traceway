package com.tracewayapp.traceway.query.logql;

/** A parsed LogQL query: one that returns lines or one that returns numbers. */
public sealed interface LogqlQuery permits LoggedLines, MetricQuery {}
