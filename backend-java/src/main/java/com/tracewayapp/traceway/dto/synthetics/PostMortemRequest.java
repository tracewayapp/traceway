package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.constraints.NotEmpty;
import java.time.Instant;
import java.util.List;
import org.hibernate.validator.constraints.CodePointLength;
import org.jspecify.annotations.Nullable;

/**
 * A post-mortem to write, or what an existing one becomes.
 *
 * @param expectedUpdatedAt the revision an edit is based on; it is refused when the document has changed since
 */
public record PostMortemRequest(
        @NotEmpty(message = "Title is required.")
        @CodePointLength(max = 200, message = "Title must be 200 characters or fewer.")
        String title,
        @MaxBytes(value = 200_000, message = "Content must be 200KB or smaller.")
        String contentMd,
        List<@Nullable String> tags,
        @Nullable Integer incidentId,
        @Nullable Instant expectedUpdatedAt) {
    public PostMortemRequest {
        title = Strings.trimSpace(title);
        tags = tags == null ? List.of() : tags;
    }
}
