package com.tracewayapp.traceway.dto.ingest;

import com.tracewayapp.traceway.json.OmitEmpty;

/** An accepted upload: an empty object, or why its contents were thrown away. */
public record UploadResponse(@OmitEmpty String discarded) {
    public static final UploadResponse STORED = new UploadResponse("");
    public static final UploadResponse TOO_LARGE = new UploadResponse("body_too_large");
}
