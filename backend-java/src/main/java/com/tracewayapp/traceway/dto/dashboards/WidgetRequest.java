package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.constraints.NotEmpty;
import org.jspecify.annotations.Nullable;

/** A widget to add, or what an existing one becomes. One that is changed without a {@code config} keeps the one it has. */
public record WidgetRequest(
        @NotEmpty(message = "Title is required.")
        String title,
        @NotEmpty
        String widgetType,
        @MaxBytes(value = MAX_CONFIG_BYTES, message = CONFIG_TOO_LARGE)
        @Nullable RawJson config) {
    public static final int MAX_CONFIG_BYTES = 32 * 1024;
    public static final String CONFIG_TOO_LARGE = "Widget configuration is too large.";

    public WidgetRequest {
        title = Strings.trimSpace(title);
    }
}
