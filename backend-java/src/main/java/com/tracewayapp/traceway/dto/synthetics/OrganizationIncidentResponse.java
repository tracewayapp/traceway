package com.tracewayapp.traceway.dto.synthetics;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.jspecify.annotations.Nullable;

/** An incident in a list that spans monitors and status pages, with the name of the one it belongs to. */
public record OrganizationIncidentResponse(@JsonUnwrapped IncidentResponse incident, @Nullable String checkName,
        @Nullable String statusPageName, int updatesCount, @Nullable Integer postMortemId) {}
