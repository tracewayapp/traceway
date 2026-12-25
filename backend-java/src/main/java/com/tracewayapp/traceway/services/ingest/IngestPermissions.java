package com.tracewayapp.traceway.services.ingest;

import com.tracewayapp.traceway.models.projects.Project;
import org.springframework.stereotype.Service;

/** What the uploads of a project may still store. */
@Service
public class IngestPermissions {
    private final IngestPlan plan;

    IngestPermissions(IngestPlan plan) {
        this.plan = plan;
    }

    /** A project without an organization has no plan to exceed. */
    public IngestPermission of(Project project) {
        return project.organizationId() == null ? IngestPermission.ALL : plan.permission(project.organizationId());
    }
}
