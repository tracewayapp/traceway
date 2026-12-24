package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.telemetry.store.EmbeddedInserts;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

@Singleton
final class EmbeddedIssueArchive implements IssueArchive {
    private final EmbeddedInserts embeddedInserts;

    @Inject
    EmbeddedIssueArchive(EmbeddedInserts embeddedInserts) {
        this.embeddedInserts = embeddedInserts;
    }

    @Override
    public void archive(UUID projectId, Collection<String> hashes) {
        Instant now = Instant.now();
        embeddedInserts.run("INSERT OR REPLACE INTO archived_exceptions (project_id, exception_hash, archived_at) VALUES (?, ?, ?)",
                hashes, hash -> new Object[] {projectId, hash, now});
    }
}
