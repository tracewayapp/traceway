package com.tracewayapp.traceway.services.profiling;

import java.util.List;

/** @param frames function names, root first */
record CallStack(List<String> frames, long hash) {
    static CallStack leafFirst(List<String> frames) {
        return rootFirst(List.copyOf(frames.reversed()));
    }

    static CallStack rootFirst(List<String> frames) {
        Fnv hash = new Fnv();
        frames.forEach(hash::add);
        return new CallStack(frames, hash.value());
    }

    boolean isEmpty() {
        return frames.isEmpty();
    }
}
