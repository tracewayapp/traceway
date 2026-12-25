package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.models.accounts.Organization;
import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.monitoring.Monitoring;
import com.tracewayapp.traceway.monitoring.TracedSpan;
import com.tracewayapp.traceway.repositories.telemetry.EndpointReads;
import com.tracewayapp.traceway.repositories.telemetry.ExceptionReads;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.transactional.OrganizationRepository;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.springframework.stereotype.Service;

/**
 * Whether a quiet project shows its empty dashboard or the setup guide, which belongs to the first 72 hours of an
 * organization only. Past them the history of the project is not read at all: that read has no useful bound in time. Both
 * ways out of the guide are remembered, since an organization does not get younger and data rarely turns back into none.
 */
@Service
class SetupGuide {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration GUIDED = Duration.ofHours(72);
    private static final Duration CLOCK_SLACK = Duration.ofHours(24);
    private final EndpointReads endpointReads;
    private final ExceptionReads exceptionReads;
    private final Db db;
    private final ProjectRepository projectRepository;
    private final OrganizationRepository organizationRepository;
    private final Set<UUID> pastSetup = ConcurrentHashMap.newKeySet();

    SetupGuide(EndpointReads endpointReads, ExceptionReads exceptionReads, Db db, ProjectRepository projectRepository,
            OrganizationRepository organizationRepository) {
        this.endpointReads = endpointReads;
        this.exceptionReads = exceptionReads;
        this.db = db;
        this.projectRepository = projectRepository;
        this.organizationRepository = organizationRepository;
    }

    /** A read that fails or takes too long never means that the project sent nothing. */
    boolean hasData(UUID projectId, Instant now) {
        if (pastSetup.contains(projectId)) {
            return true;
        }
        try {
            Instant registered = registeredAt(projectId);
            boolean hasData = Duration.between(registered, now).compareTo(GUIDED) > 0
                    || ReadDeadline.within(TIMEOUT, () -> exists(new Window(projectId, registered.minus(CLOCK_SLACK), now)));
            if (hasData) {
                pastSetup.add(projectId);
            }
            return hasData;
        } catch (RuntimeException e) {
            Log.error("dashboard overview: checking whether project " + projectId + " has data", e);
            return true;
        }
    }

    private boolean exists(Window window) {
        return exists("dashboard.count_endpoints", () -> endpointReads.exists(window))
                || exists("dashboard.count_exceptions", () -> exceptionReads.exists(window));
    }

    private static boolean exists(String name, BooleanSupplier read) {
        try (TracedSpan span = Monitoring.startSpan(name)) {
            boolean found = read.getAsBoolean();
            span.set("dashboard.found", found);
            return found;
        }
    }

    private Instant registeredAt(UUID projectId) {
        return db.transaction(() -> {
            Project project = projectRepository.findById(projectId).orElseThrow();
            return Optional.ofNullable(project.organizationId()).flatMap(id -> organizationRepository.findById(id))
                    .map(Organization::createdAt).orElse(project.createdAt());
        });
    }
}
