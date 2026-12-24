package com.tracewayapp.traceway.alerting;

import java.util.Collection;
import java.util.UUID;

/** {@code ExceptionStackTraceRepository.ArchiveByHashes}, for resolving a page together with its issue. */
public interface IssueArchive {
    void archive(UUID projectId, Collection<String> hashes);
}
