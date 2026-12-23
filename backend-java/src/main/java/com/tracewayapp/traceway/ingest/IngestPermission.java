package com.tracewayapp.traceway.ingest;

import com.tracewayapp.traceway.projects.Project;

import java.util.function.IntFunction;

/**
 * What an organization may still store. Always everything, unless an extension that sells plans registers a source.
 */
public record IngestPermission(boolean exceptions, boolean data, boolean replay) {
    public static final IngestPermission ALL = new IngestPermission(true, true, true);

    private static final class Source {
        static volatile IntFunction<IngestPermission> byOrganization = organizationId -> ALL;
    }

    public static void register(IntFunction<IngestPermission> byOrganization) {
        Source.byOrganization = byOrganization;
    }

    public static IngestPermission forOrganization(int organizationId) {
        return Source.byOrganization.apply(organizationId);
    }

    /** A project without an organization has no plan to exceed. */
    public static IngestPermission of(Project project) {
        return project.organizationId() == null ? ALL : forOrganization(project.organizationId());
    }
}
