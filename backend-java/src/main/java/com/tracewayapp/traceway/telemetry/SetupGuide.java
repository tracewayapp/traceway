package com.tracewayapp.traceway.telemetry;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.telemetry.read.EndpointReads;
import com.tracewayapp.traceway.telemetry.read.ExceptionReads;
import com.tracewayapp.traceway.telemetry.read.Loading;
import com.tracewayapp.traceway.telemetry.read.ReadDeadline;
import com.tracewayapp.traceway.telemetry.read.Window;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Whether a quiet project shows its empty dashboard or the setup guide, which belongs to the first 72 hours of an
 * organization only. Past them the history of the project is not read at all: that read has no useful bound in time. Both
 * ways out of the guide are remembered, since an organization does not get younger and data rarely turns back into none.
 */
final class SetupGuide {
    private SetupGuide() {}

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration GUIDED = Duration.ofHours(72);
    private static final Duration CLOCK_SLACK = Duration.ofHours(24);
    private static final Set<UUID> PAST_SETUP = ConcurrentHashMap.newKeySet();

    /** A read that fails or takes too long never means that the project sent nothing. */
    static boolean hasData(UUID projectId, Instant now) {
        if (PAST_SETUP.contains(projectId)) {
            return true;
        }
        try {
            Instant registered = registeredAt(projectId);
            boolean hasData = Duration.between(registered, now).compareTo(GUIDED) > 0
                    || ReadDeadline.within(TIMEOUT, () -> exists(new Window(projectId, registered.minus(CLOCK_SLACK), now)));
            if (hasData) {
                PAST_SETUP.add(projectId);
            }
            return hasData;
        } catch (RuntimeException e) {
            Log.error("dashboard overview: checking whether project " + projectId + " has data", e);
            return true;
        }
    }

    private static boolean exists(Window window) {
        return exists("dashboard.count_endpoints", "looking for endpoints", () -> EndpointReads.get().exists(window))
                || exists("dashboard.count_exceptions", "looking for exceptions", () -> ExceptionReads.get().exists(window));
    }

    private static boolean exists(String span, String failure, BooleanSupplier read) {
        return Loading.of(span, failure, () -> {
            boolean found = read.getAsBoolean();
            Monitoring.setAttribute("dashboard.found", found);
            return found;
        });
    }

    private static Instant registeredAt(UUID projectId) {
        return Db.transaction(tx -> {
            Project project = ProjectRepository.get().findById(tx, projectId).orElseThrow();
            return Optional.ofNullable(project.organizationId()).flatMap(id -> OrganizationRepository.get().findById(tx, id))
                    .map(Organization::createdAt).orElse(project.createdAt());
        });
    }
}
