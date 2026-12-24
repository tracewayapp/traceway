package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.telemetry.store.EmbeddedInserts;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

final class EmbeddedIssueArchive implements IssueArchive {
    @Override
    public void archive(UUID projectId, Collection<String> hashes) {
        Instant now = Instant.now();
        EmbeddedInserts.run("INSERT OR REPLACE INTO archived_exceptions (project_id, exception_hash, archived_at) VALUES (?, ?, ?)",
                hashes, hash -> new Object[] {projectId, hash, now});
    }
}
