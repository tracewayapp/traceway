package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** An object store that counts its reads and can fail them. */
final class MemoryObjects implements ObjectStore {
    final Map<String, byte[]> data = new ConcurrentHashMap<>();
    private final Map<String, Integer> reads = new ConcurrentHashMap<>();
    volatile Predicate<String> broken = key -> false;

    @Override
    public void write(String key, byte[] bytes) {
        data.put(key, bytes);
    }

    @Override
    public byte[] read(String key) throws IOException {
        reads.merge(key, 1, Integer::sum);
        if (broken.test(key)) {
            throw new IOException("storage down");
        }
        byte[] found = data.get(key);
        if (found == null) {
            throw new NotFoundException();
        }
        return found;
    }

    @Override
    public void delete(String key) {
        data.remove(key);
    }

    int reads(String key) {
        return reads.getOrDefault(key, 0);
    }

    int reads() {
        return reads.values().stream().mapToInt(Integer::intValue).sum();
    }
}
