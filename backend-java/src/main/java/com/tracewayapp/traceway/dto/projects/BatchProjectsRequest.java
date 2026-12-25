package com.tracewayapp.traceway.dto.projects;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;

public record BatchProjectsRequest(@Min(1) int organizationId, @NotNull List<NewProject> projects) {}
