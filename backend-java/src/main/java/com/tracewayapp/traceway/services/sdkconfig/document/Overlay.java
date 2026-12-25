package com.tracewayapp.traceway.services.sdkconfig.document;

/** Laying one partial document over another: a field that is set replaces, one that is not inherits. */
final class Overlay {
    private Overlay() {}

    static <T> T firstSet(T top, T base) {
        return top != null ? top : base;
    }
}
