package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.validation.OneOf;

/** How the span viewer draws a trace. The client sends it, gets it back and has it stored in this shape. */
public record SpanViewerPreference(
        @OneOf(value = {"tree", "flame"}, message = "layout must be tree or flame")
        String layout, boolean selfTime, boolean breakdown, boolean parentBox) {
    public static final SpanViewerPreference DEFAULT = new SpanViewerPreference("tree", false, false, false);
}
