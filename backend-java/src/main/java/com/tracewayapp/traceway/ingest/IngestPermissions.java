package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.projects.Project;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.function.IntFunction;

/** What each organization may still store. */
@Singleton
public final class IngestPermissions {
    private volatile IntFunction<IngestPermission> byOrganization = organizationId -> IngestPermission.ALL;

    @Inject
    IngestPermissions() {
}

    /** Lets an extension decide, from memory: it is asked for every upload. */
    public void decidedBy(IntFunction<IngestPermission> source) {
        byOrganization = source;
    }

    /** A project without an organization has no plan to exceed. */
    public IngestPermission of(Project project) {
        return project.organizationId() == null ? IngestPermission.ALL : byOrganization.apply(project.organizationId());
    }
}
