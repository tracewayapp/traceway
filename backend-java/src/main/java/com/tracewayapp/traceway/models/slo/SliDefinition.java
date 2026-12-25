package com.tracewayapp.traceway.models.slo;

import com.tracewayapp.traceway.json.RawJson;

/** A checked indicator, with its configuration in the form it is stored in. Two definitions that mean the same are equal. */
public record SliDefinition(String kind, RawJson config, int bucketMinutes) {}
