package com.tracewayapp.traceway.dto.synthetics;

import com.tracewayapp.traceway.models.synthetics.PostMortem;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** The edit log of a post-mortem, newest first. */
public record PostMortemActivityResponse(List<Event> events) {
    /** @param changes the names of the edited fields */
    public record Event(int id, int postMortemId, @Nullable Integer userId, String action, List<String> changes,
            Instant createdAt, @Nullable String userName) {}

    public static PostMortemActivityResponse of(List<PostMortem.EventItem> events) {
        return new PostMortemActivityResponse(events.stream().map(event -> new Event(event.id(), event.postMortemId(),
                event.userId(), event.action(), event.changes(), event.createdAt(), event.userName())).toList());
    }
}
