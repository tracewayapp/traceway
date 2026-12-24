package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.monitors.model.PostMortem;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** {@code post_mortems} and their edit log. */
public interface PostMortemRepository {
    static PostMortemRepository get() {
        return Repositories.get(PostMortemRepository.class);
    }

    /** Documents of a project; {@code search} is empty for all, every tag must be on the document. */
    record Filter(UUID projectId, String search, List<String> tags) {}

    int create(Handle tx, PostMortem postMortem);

    void update(Handle tx, PostMortem postMortem);

    /** Takes the row lock before a read-check-write, so a concurrent update on PostgreSQL waits and sees the result. */
    void lockForUpdate(Handle tx, int id, UUID projectId);

    void delete(Handle tx, int id, UUID projectId);

    Optional<PostMortem> findByIdForProject(Handle tx, int id, UUID projectId);

    Optional<PostMortem.Detail> findDetail(Handle tx, int id, UUID projectId);

    /** The document of each incident that has one. */
    Map<Integer, Integer> findIdsByIncident(Handle tx, List<Integer> incidentIds);

    List<PostMortem.ListItem> list(Handle tx, Filter filter, int limit, long offset);

    int count(Handle tx, Filter filter);

    void recordEvent(Handle tx, PostMortem.Event event);

    List<PostMortem.EventItem> listEvents(Handle tx, int postMortemId, UUID projectId, int limit);
}
