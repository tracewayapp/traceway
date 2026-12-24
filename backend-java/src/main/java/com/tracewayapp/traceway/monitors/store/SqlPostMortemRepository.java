package com.tracewayapp.traceway.monitors.store;

import com.tracewayapp.traceway.db.Database;
import com.tracewayapp.traceway.db.Like;
import com.tracewayapp.traceway.monitors.model.PostMortem;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.SqlStatement;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Post-mortems in SQLite or PostgreSQL. */
@Singleton
public final class SqlPostMortemRepository implements PostMortemRepository {
    private static final String LIST_COLUMNS = "pm.id, pm.organization_id, pm.project_id, pm.incident_id, pm.title, pm.tags, "
            + "pm.created_by, pm.updated_by, pm.created_at, pm.updated_at";
    private static final String NAMES = ", cu.name AS created_by_name, uu.name AS updated_by_name FROM post_mortems pm "
            + "LEFT JOIN users cu ON cu.id = pm.created_by LEFT JOIN users uu ON uu.id = pm.updated_by WHERE ";
    private static final String BY_ID = "pm.id = :id AND pm.project_id = :project_id";

    @Inject
    SqlPostMortemRepository() {
}

    @Override
    public int create(Handle tx, PostMortem p) {
        return bindColumns(tx.createUpdate("""
                INSERT INTO post_mortems (organization_id, project_id, incident_id, title, content_md, tags, created_by, updated_by, created_at, updated_at)
                VALUES (:organization_id, :project_id, :incident_id, :title, :content_md, :tags, :created_by, :updated_by, :created_at, :updated_at)"""), p)
                .executeAndReturnGeneratedKeys("id").mapTo(Integer.class).one();
    }

    @Override
    public void update(Handle tx, PostMortem p) {
        bindColumns(tx.createUpdate("""
                UPDATE post_mortems SET organization_id = :organization_id, incident_id = :incident_id, title = :title,
                content_md = :content_md, tags = :tags, created_by = :created_by, updated_by = :updated_by,
                created_at = :created_at, updated_at = :updated_at WHERE id = :id AND project_id = :project_id"""), p)
                .bind("id", p.id()).execute();
    }

    private static <S extends SqlStatement<S>> S bindColumns(S statement, PostMortem p) {
        return statement.bind("organization_id", p.organizationId())
                .bind("project_id", p.projectId())
                .bind("incident_id", p.incidentId())
                .bind("title", p.title())
                .bind("content_md", p.contentMd())
                .bind("tags", Database.stringListValue(p.tags()))
                .bind("created_by", p.createdBy())
                .bind("updated_by", p.updatedBy())
                .bind("created_at", p.createdAt())
                .bind("updated_at", p.updatedAt());
    }

    @Override
    public void lockForUpdate(Handle tx, int id, UUID projectId) {
        tx.createUpdate("UPDATE post_mortems SET id = id WHERE id = :id AND project_id = :project_id")
                .bind("id", id).bind("project_id", projectId).execute();
    }

    @Override
    public void delete(Handle tx, int id, UUID projectId) {
        tx.createUpdate("DELETE FROM post_mortems WHERE id = :id AND project_id = :project_id")
                .bind("id", id).bind("project_id", projectId).execute();
    }

    @Override
    public Optional<PostMortem> findByIdForProject(Handle tx, int id, UUID projectId) {
        return tx.createQuery("SELECT " + LIST_COLUMNS + ", pm.content_md FROM post_mortems pm WHERE " + BY_ID)
                .bind("id", id).bind("project_id", projectId).mapTo(PostMortem.class).findFirst();
    }

    @Override
    public Optional<PostMortem.Detail> findDetail(Handle tx, int id, UUID projectId) {
        return tx.createQuery("SELECT " + LIST_COLUMNS + ", pm.content_md" + NAMES + BY_ID)
                .bind("id", id).bind("project_id", projectId).mapTo(PostMortem.Detail.class).findFirst();
    }

    @Override
    public Map<Integer, Integer> findIdsByIncident(Handle tx, List<Integer> incidentIds) {
        Map<Integer, Integer> ids = new HashMap<>();
        if (!incidentIds.isEmpty()) {
            tx.createQuery("SELECT id, incident_id FROM post_mortems WHERE incident_id IN (<ids>)")
                    .bindList("ids", incidentIds).mapTo(PostMortem.Ref.class)
                    .forEach(ref -> ids.put(ref.incidentId(), ref.id()));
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

    private static <S extends SqlStatement<S>> S bindFilter(S statement, Filter filter) {
        statement.bind("project_id", filter.projectId());
        if (!filter.search().isEmpty()) {
            statement.bind("search", Like.contains(filter.search()));
        }
        for (int i = 0; i < filter.tags().size(); i++) {
            statement.bind("tag_" + i, "%\"" + Like.escape(filter.tags().get(i)) + "\"%");
        }
        return statement;
    }

    @Override
    public List<PostMortem.ListItem> list(Handle tx, Filter filter, int limit, long offset) {
        return bindFilter(tx.createQuery("SELECT " + LIST_COLUMNS + NAMES + matching(filter)
                + " ORDER BY pm.updated_at DESC, pm.id DESC LIMIT :limit OFFSET :offset"), filter)
                .bind("limit", limit).bind("offset", offset).mapTo(PostMortem.ListItem.class).list();
    }

    @Override
    public int count(Handle tx, Filter filter) {
        return bindFilter(tx.createQuery("SELECT COUNT(*) FROM post_mortems pm WHERE " + matching(filter)), filter)
                .mapTo(Integer.class).one();
    }

    @Override
    public void recordEvent(Handle tx, PostMortem.Event e) {
        tx.createUpdate("INSERT INTO post_mortem_events (post_mortem_id, user_id, action, changes, created_at) "
                        + "VALUES (:post_mortem_id, :user_id, :action, :changes, :created_at)")
                .bind("post_mortem_id", e.postMortemId()).bind("user_id", e.userId()).bind("action", e.action())
                .bind("changes", Database.stringListValue(e.changes())).bind("created_at", e.createdAt()).execute();
    }

    @Override
    public List<PostMortem.EventItem> listEvents(Handle tx, int postMortemId, UUID projectId, int limit) {
        return tx.createQuery("""
                        SELECT e.id, e.post_mortem_id, e.user_id, e.action, e.changes, e.created_at, u.name AS user_name
                        FROM post_mortem_events e
                        JOIN post_mortems pm ON pm.id = e.post_mortem_id
                        LEFT JOIN users u ON u.id = e.user_id
                        WHERE e.post_mortem_id = :post_mortem_id AND pm.project_id = :project_id
                        ORDER BY e.created_at DESC, e.id DESC LIMIT :limit""")
                .bind("post_mortem_id", postMortemId).bind("project_id", projectId).bind("limit", limit)
                .mapTo(PostMortem.EventItem.class).list();
    }
}
