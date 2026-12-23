package com.tracewayapp.traceway.symbolication.upload;

import com.tracewayapp.traceway.http.multipart.MultipartForm;
import com.tracewayapp.traceway.storage.ObjectStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * Stores the files of one source map upload, several at a time, each under its name and under the debug id it carries.
 * Where two files want the same key, the later one of the form is what stays.
 */
final class SourceMapUpload {
    private static final int CONCURRENCY = 8;
    private static final int BUDGET_BYTES = 128 << 20;
    /** Shared by all uploads, so parallel ones cannot multiply how many file bytes are held in memory. */
    private static final Semaphore BUDGET = new Semaphore(BUDGET_BYTES, true);

    /** The place in the form of the file a key was last written from. */
    private static final class Written {
        private int index = -1;
    }

    private final UUID projectId;
    private final ObjectStore store;
    private final Map<String, Written> writes = new ConcurrentHashMap<>();
    private final List<String> stored = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean failed;

    SourceMapUpload(UUID projectId, ObjectStore store) {
        this.projectId = projectId;
        this.store = store;
    }

    /** Stops at the first file that fails; what was stored until then stays and is told to the {@link UploadListener}. */
    void store(List<MultipartForm.File> files) throws IOException {
        try (ExecutorService workers = Executors.newFixedThreadPool(CONCURRENCY, Thread.ofVirtual().factory())) {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < files.size(); i++) {
                int index = i;
                results.add(workers.submit(() -> {
                    storeFile(index, files.get(index));
                    return null;
                }));
            }
            for (Future<?> result : results) {
                result.get();
            }
        } catch (ExecutionException e) {
            throw new IOException(e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while storing source maps", e);
        } finally {
            if (!stored.isEmpty()) {
                UploadListener.get().sourceMapsUploaded(projectId, List.copyOf(stored));
            }
        }
    }

    private void storeFile(int index, MultipartForm.File file) throws IOException, InterruptedException {
        int budget = (int) Math.clamp(file.size(), 1, BUDGET_BYTES);
        BUDGET.acquire(budget);
        try {
            if (failed) {
                return;
            }
            byte[] data = file.read();
            write(index, file.name(), data);
            String debugId = DebugIds.extract(file.name(), data);
            if (!debugId.isEmpty()) {
                write(index, file.name().endsWith(".map") ? DebugIds.mapName(debugId) : DebugIds.bundleName(debugId), data);
            }
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw new IOException("failed to store source map " + file.name() + ": " + e.getMessage(), e);
        } finally {
            BUDGET.release(budget);
        }
    }

    private void write(int index, String name, byte[] data) throws IOException {
        String key = SymbolKeys.sourceMap(projectId, name);
        Written written = writes.computeIfAbsent(key, k -> new Written());
        synchronized (written) {
            if (written.index > index) {
                return;
            }
            store.write(key, data);
            written.index = index;
            UploadListener.get().sourceMapStored(projectId, name);
            stored.add(name);
        }
    }
}
