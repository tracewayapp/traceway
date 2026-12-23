package com.tracewayapp.traceway.profiling;

import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.GoStrings;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Set;
import java.util.UUID;

/** The original bytes of native uploads, kept to download or read again. Off unless {@code PROFILE_ARCHIVE_RAW} is true. */
public final class ProfileArchive {
    private static final Set<String> TRUE = Set.of("1", "t", "T", "true", "TRUE", "True");

    private final boolean enabled;

    public ProfileArchive(String setting) {
        this.enabled = TRUE.contains(GoStrings.trimSpace(setting));
    }

    boolean enabled() {
        return enabled;
    }

    static String key(UUID projectId, UUID uploadId, Instant receivedAt) {
        String day = DateTimeFormatter.BASIC_ISO_DATE.format(receivedAt.atOffset(ZoneOffset.UTC).toLocalDate());
        return "profiles/" + projectId + "/" + day + "/" + uploadId + ".pprof";
    }

    /** Writes in the background: the profile is stored either way. */
    void write(String key, byte[] upload) {
        Thread.ofVirtual().name("profile-archive").start(() -> {
            try {
                ObjectStore.get().write(key, upload);
            } catch (IOException | RuntimeException e) {
                Log.error("failed to write profile archive (key=" + key + ")", e);
            }
        });
    }
}
