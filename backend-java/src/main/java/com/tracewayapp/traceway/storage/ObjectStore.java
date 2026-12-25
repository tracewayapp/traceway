package com.tracewayapp.traceway.storage;

import com.tracewayapp.traceway.config.FileSettings;
import java.io.IOException;
import java.time.Duration;

/**
 * Where uploads live: source maps, session recordings, status page logos, check screenshots.
 * Keys are relative slash-separated paths such as {@code synthetics/<project>/12/34.png}.
 */
public interface ObjectStore {
    /** {@code storage.ErrNotFound}. */
    final class NotFoundException extends IOException {
        public NotFoundException() {
            super("storage: object not found");
        }
    }

    void write(String key, byte[] data) throws IOException;

    /** Throws {@link NotFoundException} when there is no such object. */
    byte[] read(String key) throws IOException;

    /** This store, except that all calls to the result together have {@code limit}. The local disk knows no limit. */
    default ObjectStore within(Duration limit) {
        return this;
    }

    /** Deleting an object that does not exist succeeds. */
    void delete(String key) throws IOException;

    /** The one of {@code STORAGE_TYPE}. A wrong setup stops the start. */
    static ObjectStore open(FileSettings settings) {
        try {
            return choose(settings);
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("failed to initialize storage: " + e.getMessage(), e);
        }
    }

    private static ObjectStore choose(FileSettings settings) throws IOException {
        return switch (settings.type()) {
            case "local" -> new LocalStore(settings.path());
            case "s3" -> {
                FileSettings.S3 s3 = settings.s3();
                if (s3.bucket().isEmpty()) {
                    throw new IllegalArgumentException("S3_BUCKET is required when STORAGE_TYPE=s3");
                }
                if (s3.region().isEmpty()) {
                    throw new IllegalArgumentException("S3_REGION is required when STORAGE_TYPE=s3");
                }
                yield new S3Store(s3.bucket(), s3.region(), s3.endpoint(),
                        AwsCredentials.configured(s3.accessKey(), s3.secretKey()));
            }
            default -> throw new IllegalArgumentException("unknown STORAGE_TYPE: " + settings.type());
        };
    }
}
