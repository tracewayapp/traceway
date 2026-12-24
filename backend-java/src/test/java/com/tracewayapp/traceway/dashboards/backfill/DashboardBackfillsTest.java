package com.tracewayapp.traceway.dashboards.backfill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.alerting.ClosesDatabases;
import com.tracewayapp.traceway.alerting.TestServer;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.ProjectDashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.StarredWidget;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.DashboardRepository;
import com.tracewayapp.traceway.dashboards.DashboardsModule;
import com.tracewayapp.traceway.dashboards.Definitions;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.projects.ProjectRepository;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

@ExtendWith(ClosesDatabases.class)
class DashboardBackfillsTest {
    private static final String SOURCES = """
            {"sources":[{"type":"metric","name":"cpu.used_pcnt","aggregation":"avg"}]}""";
    private static final Instant CREATED = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    private TestServer server;
    private Parts parts;
    private Db db;

    @BeforeEach
    void start(@TempDir Path directory) throws Exception {
        server = new TestServer(directory, Map.of());
        parts = server.parts;
        db = server.db;
        parts.get(DashboardsModule.class).init(parts.get(App.class));
    }

    private UUID project(String name, String framework) {
        return db.transaction(tx -> parts.get(ProjectRepository.class).createWithOrganization(tx, name, framework, server.organization).id());
    }

    private void change(String sql, Object... values) {
        db.transaction(tx -> tx.execute(sql, values));
    }

    private int number(String sql, Object... values) {
        return db.transaction(tx -> tx.select(sql, values).mapTo(Integer.class).one());
    }

    private List<Integer> group(UUID project, String name, boolean isDefault, String... titles) {
        change("""
                INSERT INTO widget_groups (project_id, name, description, is_default, created_at, updated_at)
                VALUES (?, ?, NULL, ?, ?, ?)""", project, name, isDefault, CREATED, CREATED);
        int group = number("SELECT MAX(id) FROM widget_groups");
        List<Integer> widgets = new ArrayList<>();
        for (String title : titles) {
            change("""
                    INSERT INTO widget_group_widgets (widget_group_id, title, widget_type, config, position, created_at, updated_at)
                    VALUES (?, ?, 'line_chart', ?, ?, ?, ?)""", group, title, SOURCES, widgets.size(), CREATED, CREATED);
            widgets.add(number("SELECT MAX(id) FROM widget_group_widgets"));
        }
        return widgets;
    }

    private List<Dashboard> dashboards(UUID project) {
        return db.transaction(tx -> parts.get(DashboardRepository.class).findByProject(tx, project));
    }

    private List<String> names(UUID project) {
        return dashboards(project).stream().map(Dashboard::name).toList();
    }

    @Test
    void widgetGroupsBecomeDashboardsOnce() throws Exception {
        List<Integer> custom = group(server.project, "Custom", false, "A", "B");
        group(server.project, "CPU / Mem", true, "CPU Usage");
        change("INSERT INTO starred_widgets (widget_id, position, col_span, size, created_at) VALUES (?, 3, 2, 'md', ?)",
                custom.get(1), CREATED);

        parts.get(DashboardBackfills.class).run();

        assertEquals(List.of("CPU / Mem", "Custom"), names(server.project), "the default group is the first tab");
        Dashboard converted = dashboards(server.project).get(1);
        assertEquals(server.organization, converted.organizationId());
        assertEquals("", converted.description());
        assertNull(converted.templateKey(), "a migrated group was not installed from a template");
        List<Widget> widgets = Definitions.parse(converted.definition()).widgets();
        assertEquals(List.of("A", "B"), widgets.stream().map(Widget::title).toList());
        assertTrue(RawJson.sameValue(new RawJson(SOURCES), widgets.get(0).config()));
        for (Widget w : widgets) {
            assertTrue(w.id().matches("w_[0-9a-f]{8}"), w.id());
        }
        List<StarredWidget> starred = db.transaction(tx -> parts.get(DashboardRepository.class).findStarred(tx, server.project));
        assertEquals(1, starred.size());
        StarredWidget star = starred.get(0);
        assertEquals(new StarredWidget(star.id(), server.project, converted.id(), widgets.get(1).id(), 3, 2, "md", CREATED), star);

        parts.get(DashboardBackfills.class).run();
        assertEquals(2, dashboards(server.project).size());

        change("DELETE FROM starred_dashboard_widgets");
        change("DELETE FROM project_dashboards");
        change("DELETE FROM dashboards");
        parts.get(DashboardBackfills.class).run();
        assertEquals(0, number("SELECT COUNT(*) FROM dashboards"), "deleted dashboards stay deleted");
        assertEquals(1, number("SELECT COUNT(*) FROM backfill_runs WHERE name = 'dashboards'"));
    }

    @Test
    void aDatabaseWithoutGroupsIsMarkedToo() throws Exception {
        parts.get(DashboardBackfills.class).run();
        assertEquals(0, number("SELECT COUNT(*) FROM dashboards"));
        assertEquals(1, number("SELECT COUNT(*) FROM backfill_runs WHERE name = 'dashboards'"));
    }

    @Test
    void longNamesAreCut() throws Exception {
        group(server.project, "x".repeat(150), false, "W");
        parts.get(DashboardBackfills.class).run();
        assertEquals(List.of("x".repeat(100)), names(server.project));
    }

    @Test
    void namesAreUniqueWithinTheOrganization() throws Exception {
        List<UUID> projects = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            UUID id = new UUID(0, i);
            change("""
                    INSERT INTO projects (id, name, token, framework, organization_id, created_at)
                    VALUES (?, ?, ?, 'gin', ?, ?)""", id, i == 1 ? "Alpha" : "Beta", "token-" + i, server.organization, CREATED);
            projects.add(id);
        }
        group(projects.get(0), "CPU / Mem", false, "A");
        group(projects.get(1), "cpu / mem", false, "B");
        group(projects.get(2), "CPU / Mem", false, "C");

        parts.get(DashboardBackfills.class).run();

        assertEquals(List.of("CPU / Mem"), names(projects.get(0)));
        assertEquals(List.of("cpu / mem (Beta)"), names(projects.get(1)));
        assertEquals(List.of("CPU / Mem (Beta) 2"), names(projects.get(2)));
    }

    private Dashboard installed(String templateKey, List<Widget> widgets) {
        return db.transaction(tx -> {
            DashboardRepository dashboards = parts.get(DashboardRepository.class);
            int id = dashboards.create(tx, new Dashboard(0, server.organization, "Installed", "", Definitions.write(widgets),
                    templateKey, null, CREATED, CREATED));
            return dashboards.findById(tx, id).orElseThrow();
        });
    }

    private List<Widget> widgets(Dashboard dashboard) throws Exception {
        return Definitions.parse(db.transaction(tx -> parts.get(DashboardRepository.class).findById(tx, dashboard.id())).orElseThrow()
                .definition()).widgets();
    }

    private static Widget chart(String id, String sources) {
        return new Widget(id, id, "line_chart", new RawJson("{\"showLegend\":true,\"sources\":" + sources + "}"));
    }

    @Test
    void untouchedOtelAgentWidgetsTakeTheSourcesOfTheTemplate() throws Exception {
        List<Widget> before = List.of(
                chart("w_cpu", "[{\"type\":\"metric\",\"name\":\"system.cpu.utilization\",\"aggregation\":\"avg\"}]"),
                chart("w_net", "[{\"type\":\"metric\",\"name\":\"system.network.io\",\"aggregation\":\"avg\",\"groupBy\":\"device\"}]"),
                chart("w_custom", "[{\"type\":\"metric\",\"name\":\"http.requests\",\"aggregation\":\"avg\"}]"),
                new Widget("w_text", "Notes", "text", new RawJson("{\"text\":\"hello\"}")));
        Dashboard dashboard = installed("traceway-otel-agent", before);

        parts.get(DashboardBackfills.class).run();

        List<Widget> after = widgets(dashboard);
        String cpu = RawJson.treeOrNull(after.get(0).config()).toString();
        assertTrue(cpu.contains("\"complement\":true") && cpu.contains("\"showLegend\":true"), cpu);
        assertEquals(before.stream().map(Widget::id).toList(), after.stream().map(Widget::id).toList());
        for (int i = 1; i < before.size(); i++) {
            assertTrue(RawJson.sameValue(before.get(i).config(), after.get(i).config()), before.get(i).id());
        }
    }

    @Test
    void theFilesystemWidgetLosesTheFilterThatMatchedNothing() throws Exception {
        List<Widget> before = Definitions.withIds(Templates.of("0076_update_template_traceway_otel_agent_sources.up.sql"));
        Widget reordered = chart("w_jsonb", """
                [{"name": "system.filesystem.utilization", "type": "metric", "label": "Used", "groupBy": "server_name", \
                "tagFilters": {"state": "used"}, "aggregation": "max"}]""");
        Widget edited = chart("w_edited", """
                [{"type":"metric","name":"system.filesystem.utilization","aggregation":"max","tagFilters":{"state":"used"},\
                "groupBy":"mountpoint","label":"Used"}]""");
        List<Widget> all = new ArrayList<>(before);
        all.add(reordered);
        all.add(edited);
        Dashboard dashboard = installed("traceway-otel-agent", all);

        parts.get(DashboardBackfills.class).run();

        for (Widget w : widgets(dashboard)) {
            String config = RawJson.treeOrNull(w.config()).toString();
            if (w.title().equals("Filesystem Utilization") || w.id().equals("w_jsonb")) {
                assertTrue(config.contains("\"tagFilters\":{\"mode\":\"rw\"}") && !config.contains("\"state\""), config);
            } else {
                Widget old = all.stream().filter(o -> o.id().equals(w.id())).findFirst().orElseThrow();
                assertTrue(RawJson.sameValue(old.config(), w.config()), w.title());
            }
        }
    }

    @Test
    void browserProjectsGetTheirDefaultDashboardOnce() throws Exception {
        UUID react = project("react", "react");
        List<UUID> all = List.of(react, project("vuejs", "vuejs"), project("svelte", "svelte"), project("jquery", "jquery"));
        for (UUID id : all) {
            assertEquals(1, dashboards(id).size());
        }
        // As if the project were older than the template and had a dashboard of its own.
        change("UPDATE dashboards SET template_key = NULL, definition = '{\"schemaVersion\":1,\"widgets\":[]}' WHERE id = ?",
                dashboards(react).get(0).id());

        parts.get(DashboardBackfills.class).run();

        List<Dashboard> tabs = dashboards(react);
        assertEquals(2, tabs.size());
        assertTrue(RawJson.sameValue(new RawJson("{\"schemaVersion\":1,\"widgets\":[]}"), tabs.get(0).definition()));
        assertEquals("browser-performance", tabs.get(1).templateKey());
        assertEquals(5, number("SELECT COUNT(*) FROM project_dashboards"));

        for (ProjectDashboard a : db.transaction(tx -> parts.get(DashboardRepository.class).findAssignmentsByProject(tx, react))) {
            db.transaction(tx -> {
                parts.get(DashboardRepository.class).unassign(tx, react, a.dashboardId());
                return null;
            });
        }
        parts.get(DashboardBackfills.class).run();
        assertEquals(3, number("SELECT COUNT(*) FROM project_dashboards"), "a removed default stays removed");
    }
}
