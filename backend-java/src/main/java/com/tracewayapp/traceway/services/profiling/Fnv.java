package com.tracewayapp.traceway.services.profiling;

import java.nio.charset.StandardCharsets;

/** FNV-1a over texts that each end in a zero byte. Stacks are stored under it, so every server has to agree on the value. */
final class Fnv {
    private static final long OFFSET = 0xcbf29ce484222325L;
    private static final long PRIME = 0x100000001b3L;

    private long hash = OFFSET;

    Fnv add(String text) {
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            hash = (hash ^ (b & 0xff)) * PRIME;
        }
        hash *= PRIME;
        return this;
    }

    long value() {
        return hash;
    }
}
