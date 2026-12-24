package com.tracewayapp.traceway.storage;

import com.tracewayapp.traceway.config.Config;

import java.io.IOException;
import java.time.Duration;

/**
 * Where uploads live ({@code storage.Store}): source maps, session recordings, status page logos, check screenshots.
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

    /** The store {@link #init} opened. */
    static ObjectStore get() {
        ObjectStore store = Opened.store;
        if (store == null) {
            throw new IllegalStateException("the object store is not initialized");
        }
        return store;
    }

    /** {@code storage.Init}: STORAGE_TYPE local (the default) or s3; a wrong setup stops the start. */
    static void init(Config cfg) {
        try {
            install(open(cfg));
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException("failed to initialize storage: " + e.getMessage(), e);
        }
    }

    /** Uses {@code store} from now on (tests). */
    static void install(ObjectStore store) {
        Opened.store = store;
    }

    private static ObjectStore open(Config cfg) throws IOException {
        return switch (cfg.storageType) {
            case "", "local" -> new LocalStore(cfg.storagePath.isEmpty() ? "./storage" : cfg.storagePath);
            case "s3" -> {
                if (cfg.s3Bucket.isEmpty()) {
                    throw new IllegalArgumentException("S3_BUCKET is required when STORAGE_TYPE=s3");
                }
                if (cfg.s3Region.isEmpty()) {
                    throw new IllegalArgumentException("S3_REGION is required when STORAGE_TYPE=s3");
                }
                yield new S3Store(cfg.s3Bucket, cfg.s3Region, cfg.s3Endpoint,
                        AwsCredentials.configured(cfg.s3AccessKey, cfg.s3SecretKey));
            }
            default -> throw new IllegalArgumentException("unknown STORAGE_TYPE: " + cfg.storageType);
        };
    }

    /** Holds the open store; an interface field cannot be reassigned. */
    final class Opened {
        private static volatile ObjectStore store;

        private Opened() {}
    }
}
