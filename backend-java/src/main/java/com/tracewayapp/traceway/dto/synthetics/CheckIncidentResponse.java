package com.tracewayapp.traceway.dto.synthetics;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.jspecify.annotations.Nullable;

/** An incident on the page of its monitor. */
public record CheckIncidentResponse(@JsonUnwrapped IncidentResponse incident, int updatesCount, @Nullable Integer postMortemId) {}
