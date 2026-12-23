package com.tracewayapp.traceway.sdkconfig.document;

import static com.tracewayapp.traceway.sdkconfig.document.Overlay.firstSet;

import com.fasterxml.jackson.annotation.JsonInclude;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record BufferSettings(Long maxBytes, Long maxAgeSeconds, Long replayMaxBytes, Boolean persist) {
    static final long MAX_BYTES = 64L << 20;

    static BufferSettings overlay(BufferSettings base, BufferSettings top) {
        if (base == null || top == null) {
            return firstSet(top, base);
        }
        return new BufferSettings(firstSet(top.maxBytes, base.maxBytes), firstSet(top.maxAgeSeconds, base.maxAgeSeconds),
                firstSet(top.replayMaxBytes, base.replayMaxBytes), firstSet(top.persist, base.persist));
    }
}
