package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** A team to create, or what an existing one becomes. An edit leaves a list alone that it does not name. */
public record TeamRequest(
        @NotEmpty(message = "A team name is required.")
        @MaxBytes(value = 100, message = "The team name can be at most 100 characters.")
        String name,
        String description,
        @Nullable List<@Nullable Integer> memberUserIds,
        @Nullable List<@Nullable UUID> projectIds) {}
