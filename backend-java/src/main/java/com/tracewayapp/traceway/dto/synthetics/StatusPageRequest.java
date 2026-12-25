package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.validation.MaxBytes;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * A status page to create, or what an existing one becomes.
 *
 * @param expectedUpdatedAt the revision the caller read, or empty; an agent has to send it with an update
 */
public record StatusPageRequest(
        @NotEmpty(message = "Name is required.")
        @MaxBytes(value = 200, message = "Name must be 200 characters or fewer.")
        String name,
        @Pattern(regexp = StatusPage.SLUG, message = "Slug must be 3-60 characters of lowercase letters, digits, and hyphens.")
        String slug,
        boolean isPublic,
        @NotEmpty(message = "Select at least one check.")
        @Size(max = 50, message = "A status page can show at most 50 checks.")
        List<@Nullable Integer> checkIds,
        @MaxBytes(value = 500, message = "Description must be 500 characters or fewer.")
        String description,
        String customDomain,
        String expectedUpdatedAt) {
    public StatusPageRequest {
        name = Strings.trimSpace(name);
        slug = Strings.trimSpace(slug).toLowerCase(Locale.ROOT);
        checkIds = checkIds == null ? List.of() : checkIds.stream().map(id -> id == null ? 0 : id).toList();
        description = Strings.trimSpace(description);
        customDomain = Strings.trimSpace(customDomain).toLowerCase(Locale.ROOT);
    }
}
