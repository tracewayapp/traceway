package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.db.Repositories;
import java.util.Collection;
import java.util.UUID;

/** {@code ExceptionStackTraceRepository.ArchiveByHashes}, for resolving a page together with its issue. */
public interface IssueArchive {
    static IssueArchive get() {
        return Repositories.get(IssueArchive.class);
    }

    void archive(UUID projectId, Collection<String> hashes);
}
