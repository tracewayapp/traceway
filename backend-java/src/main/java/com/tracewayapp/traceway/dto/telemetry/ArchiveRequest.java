package com.tracewayapp.traceway.dto.telemetry;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The issues to archive.
 *
 * @param resolvePages also resolves the on-call pages they opened
 */
public record ArchiveRequest(@Nullable List<String> hashes, boolean resolvePages) {}
