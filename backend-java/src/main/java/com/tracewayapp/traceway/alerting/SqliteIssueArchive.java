package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.db.SqlTimes;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;

final class SqliteIssueArchive implements IssueArchive {
    @Override
    public void archive(UUID projectId, Collection<String> hashes) {
        String now = SqlTimes.fixedNano(Instant.now());
        Db.telemetry().useHandle(h -> hashes.forEach(hash -> h.execute("INSERT OR REPLACE INTO archived_exceptions"
                + " (project_id, exception_hash, archived_at) VALUES (?, ?, ?)", projectId.toString(), hash, now)));
    }
}
