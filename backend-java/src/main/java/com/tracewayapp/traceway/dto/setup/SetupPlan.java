package com.tracewayapp.traceway.dto.setup;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** The projects a setup agent proposes. It is stored as it is, and shown to the member who decides. */
public record SetupPlan(@Nullable List<PlannedProject> projects) {}
