package com.tracewayapp.traceway.repositories.transactional;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.models.synthetics.PostMortem;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.simple.JdbcClient.StatementSpec;
import org.springframework.stereotype.Repository;

/** Post-mortems in SQLite or PostgreSQL. */
@Repository
public class PostMortemRepository {
    /** Documents of a project; {@code search} is empty for all, every tag must be on the document. */
    public record Filter(UUID projectId, String search, List<String> tags) {}

    private static final String LIST_COLUMNS = "pm.id, pm.organization_id, pm.project_id, pm.incident_id, pm.title, pm.tags, "
            + "pm.created_by, pm.updated_by, pm.created_at, pm.updated_at";
    private static final String NAMES = ", cu.name AS created_by_name, uu.name AS updated_by_name FROM post_mortems pm "
            + "LEFT JOIN users cu ON cu.id = pm.created_by LEFT JOIN users uu ON uu.id = pm.updated_by WHERE ";
    private static final String BY_ID = "pm.id = :id AND pm.project_id = :project_id";

    private final JdbcClient jdbc;

    PostMortemRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public int create(PostMortem document) {
        return bindColumns(jdbc.sql("""
                INSERT INTO post_mortems (organization_id, project_id, incident_id, title, content_md, tags, created_by,
                    updated_by, created_at, updated_at)
                VALUES (:organization_id, :project_id, :incident_id, :title, :content_md, :tags, :created_by,
                    :updated_by, :created_at, :updated_at)
                RETURNING id"""), document).query(Integer.class).single();
    }

    public void update(PostMortem document) {
        bindColumns(jdbc.sql("""
                UPDATE post_mortems SET organization_id = :organization_id, incident_id = :incident_id, title = :title,
                content_md = :content_md, tags = :tags, created_by = :created_by, updated_by = :updated_by,
                created_at = :created_at, updated_at = :updated_at WHERE id = :id AND project_id = :project_id"""), document)
                .param("id", document.id()).update();
    }

    private static StatementSpec bindColumns(StatementSpec statement, PostMortem document) {
        return statement.param("organization_id", document.organizationId())
                .param("project_id", document.projectId())
                .param("incident_id", document.incidentId())
                .param("title", document.title())
                .param("content_md", document.contentMd())
                .param("tags", Database.stringListValue(document.tags()))
                .param("created_by", document.createdBy())
                .param("updated_by", document.updatedBy())
                .param("created_at", document.createdAt())
                .param("updated_at", document.updatedAt());
    }

    /** Takes the row lock before a read-check-write, so a concurrent update on PostgreSQL waits and sees the result. */
    public void lockForUpdate(int id, UUID projectId) {
        jdbc.sql("UPDATE post_mortems SET id = id WHERE id = :id AND project_id = :project_id")
                .param("id", id).param("project_id", projectId).update();
    }

    public void delete(int id, UUID projectId) {
        jdbc.sql("DELETE FROM post_mortems WHERE id = :id AND project_id = :project_id")
                .param("id", id).param("project_id", projectId).update();
    }

    public Optional<PostMortem> findByIdForProject(int id, UUID projectId) {
        return jdbc.sql("SELECT " + LIST_COLUMNS + ", pm.content_md FROM post_mortems pm WHERE " + BY_ID)
                .param("id", id).param("project_id", projectId).query(PostMortem.class).optional();
    }

    public Optional<PostMortem.Detail> findDetail(int id, UUID projectId) {
        return jdbc.sql("SELECT " + LIST_COLUMNS + ", pm.content_md" + NAMES + BY_ID)
                .param("id", id).param("project_id", projectId).query(PostMortem.Detail.class).optional();
    }

    /** The document of each incident that has one. */
    public Map<Integer, Integer> findIdsByIncident(List<Integer> incidentIds) {
        Map<Integer, Integer> ids = new HashMap<>();
        if (!incidentIds.isEmpty()) {
            jdbc.sql("SELECT id, incident_id FROM post_mortems WHERE incident_id IN (:ids)")
                    .param("ids", incidentIds).query(PostMortem.Ref.class)
                    .list().forEach(ref -> ids.put(ref.incidentId(), ref.id()));
        }
        return ids;
    }

    private static String matching(Filter filter) {
        StringBuilder where = new StringBuilder("pm.project_id = :project_id");
        if (!filter.search().isEmpty()) {
            where.append(" AND (LOWER(pm.title) LIKE :search ESCAPE '!' OR LOWER(pm.content_md) LIKE :search ESCAPE '!' "
                    + "OR LOWER(pm.tags) LIKE :search ESCAPE '!')");
        }
        for (int i = 0; i < filter.tags().size(); i++) {
            where.append(" AND pm.tags LIKE :tag_").append(i).append(Like.ESCAPE);
        }
        return where.toString();
    }

    private static StatementSpec bindFilter(StatementSpec statement, Filter filter) {
        statement.param("project_id", filter.projectId());
        if (!filter.search().isEmpty()) {
            statement.param("search", Like.contains(filter.search()));
        }
        for (int i = 0; i < filter.tags().size(); i++) {
            statement.param("tag_" + i, "%\"" + Like.escape(filter.tags().get(i)) + "\"%");
        }
        return statement;
    }

    public List<PostMortem.ListItem> list(Filter filter, int limit, long offset) {
        return bindFilter(jdbc.sql("SELECT " + LIST_COLUMNS + NAMES + matching(filter)
                + " ORDER BY pm.updated_at DESC, pm.id DESC LIMIT :limit OFFSET :offset"), filter)
                .param("limit", limit).param("offset", offset).query(PostMortem.ListItem.class).list();
    }

    public int count(Filter filter) {
        return bindFilter(jdbc.sql("SELECT COUNT(*) FROM post_mortems pm WHERE " + matching(filter)), filter)
                .query(Integer.class).single();
    }

    public void recordEvent(PostMortem.Event event) {
        jdbc.sql("INSERT INTO post_mortem_events (post_mortem_id, user_id, action, changes, created_at) "
                        + "VALUES (:post_mortem_id, :user_id, :action, :changes, :created_at)")
                .param("post_mortem_id", event.postMortemId()).param("user_id", event.userId()).param("action", event.action())
                .param("changes", Database.stringListValue(event.changes())).param("created_at", event.createdAt()).update();
    }

    public List<PostMortem.EventItem> listEvents(int postMortemId, UUID projectId, int limit) {
        return jdbc.sql("""
                        SELECT e.id, e.post_mortem_id, e.user_id, e.action, e.changes, e.created_at, u.name AS user_name
                        FROM post_mortem_events e
                        JOIN post_mortems pm ON pm.id = e.post_mortem_id
                        LEFT JOIN users u ON u.id = e.user_id
                        WHERE e.post_mortem_id = :post_mortem_id AND pm.project_id = :project_id
                        ORDER BY e.created_at DESC, e.id DESC LIMIT :limit""")
                .param("post_mortem_id", postMortemId).param("project_id", projectId).param("limit", limit)
                .query(PostMortem.EventItem.class).list();
    }
}
