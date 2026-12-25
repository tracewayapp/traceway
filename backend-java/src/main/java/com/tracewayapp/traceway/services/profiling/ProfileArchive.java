package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** The original bytes of native uploads, kept to download or read again. Off unless {@code PROFILE_ARCHIVE_RAW} is true. */
@Service
class ProfileArchive {
    private final ObjectStore objectStore;
    private final boolean enabled;

    ProfileArchive(ObjectStore objectStore, Config config) {
        this.objectStore = objectStore;
        this.enabled = config.files().keepProfiles();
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
                objectStore.write(key, upload);
            } catch (IOException | RuntimeException e) {
                Log.error("failed to write profile archive (key=" + key + ")", e);
            }
        });
    }
}
