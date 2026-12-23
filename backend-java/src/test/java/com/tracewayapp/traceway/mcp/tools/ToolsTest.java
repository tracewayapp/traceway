package com.tracewayapp.traceway.mcp.tools;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tracewayapp.traceway.mcp.api.ApiClient;
import com.tracewayapp.traceway.mcp.api.ApiTransport;
import com.tracewayapp.traceway.mcp.json.SegmentJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The tools of the write server against a scripted API. The cases come from Go's cli/pkg/mcpserver and cli/pkg/client. */
class ToolsTest {
    private static final String PROJECT = "project_id: 'p-1'";
    private static final Toolbox TOOLS = new Toolbox(true, false);

    private final List<ApiTransport.Request> requests = new ArrayList<>();
    private int status = 200;
    private String answer = "{}";

    /** @param arguments JSON with single quotes and bare names, for legibility */
    private String call(String tool, String arguments) throws Exception {
        ApiTransport api = request -> {
            requests.add(request);
            return new ApiTransport.Response(status, answer.getBytes(StandardCharsets.UTF_8));
        };
        Map<String, Object> read = json(arguments);
        return new String(TOOLS.named(tool).answer(new ToolCall(new ApiClient(api, "token"), "https://t.example"), read), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> json(String relaxed) throws Exception {
        String strict = relaxed.replace('\'', '"').replaceAll("([{,]\\s*)([A-Za-z_]+)\\s*:", "$1\"$2\":");
        return SegmentJson.read(strict.getBytes(StandardCharsets.UTF_8)).decodeObject();
    }

    private String refused(String tool, String arguments) {
        return assertThrows(Tool.CallException.class, () -> call(tool, arguments), arguments).getMessage();
    }

    private ApiTransport.Request sent() {
        return requests.getLast();
    }

    private Map<String, Object> body() throws Exception {
        return SegmentJson.read(sent().body()).decodeObject();
    }

    // ---- the surface ----------------------------------------------------------------------------------------------

    @Test
    void eachServerOffersItsTools() {
        assertEquals(46, new Toolbox(false, false).all().size());
        assertEquals(100, TOOLS.all().size());
        assertTrue(new Toolbox(true, true).all().size() > 100);
    }

    // ---- requests -------------------------------------------------------------------------------------------------

    @Test
    void pagesDefaultToTheActiveOnes() throws Exception {
        call("list_pages", "{" + PROJECT + "}");
        assertEquals("POST /api/pages?projectId=p-1", sent().method() + " " + sent().path());
        assertEquals("active", body().get("status"));
        assertEquals("token", sent().bearer());
    }

    @Test
    void aListIsWrapped() throws Exception {
        answer = "[{\"id\":1}]";
        assertEquals("{\"data\":[{\"id\":1}]}", call("list_notification_rules", "{" + PROJECT + "}"));
    }

    @Test
    void aPostMortemKeepsWhatIsNotChanged() throws Exception {
        answer = "{\"id\":3,\"title\":\"Keep me\",\"contentMd\":\"old\",\"tags\":[\"a\"],\"incidentId\":null,\"updatedAt\":\"2026-10-15T10:05:00Z\"}";
        call("update_post_mortem", "{" + PROJECT + ", id: 3, content_md: 'new', expected_updated_at: '2026-10-15T10:00:00Z'}");
        assertEquals("PUT", sent().method());
        assertEquals("Keep me", body().get("title"));
        assertEquals("new", body().get("contentMd"));
        assertEquals("2026-10-15T10:00:00Z", body().get("expectedUpdatedAt"), "the revision the agent read");
    }

    @Test
    void replacingADocumentNeedsItsRevision() {
        assertTrue(refused("update_post_mortem", "{" + PROJECT + ", id: 3, content_md: 'new'}").contains("expected_updated_at"));
        assertTrue(requests.isEmpty());
    }

    @Test
    void theApisReasonReachesTheModel() {
        status = 403;
        answer = "{\"error\":\"Agent write access is turned off for this organization.\"}";
        String message = refused("acknowledge_page", "{" + PROJECT + ", id: 4}");
        assertTrue(message.contains("turned off") && message.contains("error=forbidden"), message);
        status = 401;
        assertTrue(refused("acknowledge_page", "{" + PROJECT + ", id: 4}").contains("error=token_expired"));
    }

    @Test
    void withoutAProjectTheHintIsToListThem() {
        assertTrue(refused("list_exceptions", "{}").contains("list_projects"));
        assertTrue(requests.isEmpty());
    }

    // ---- alerting configuration ------------------------------------------------------------------------------------

    @Test
    void alertingRequestsNameTheOrganizationAndTheAuditedProject() throws Exception {
        call("create_team", "{" + PROJECT + ", organization_id: 7, data: {name: 'Ops'}}");
        assertEquals("POST /api/organizations/7/teams?projectId=p-1", sent().method() + " " + sent().path());
        assertEquals("Ops", body().get("name"));
        call("update_contact_method", "{" + PROJECT + ", id: 9, data: {enabled: false}}");
        assertEquals("PUT /api/contact-methods/9?projectId=p-1", sent().method() + " " + sent().path());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "create_team|data: {name: 'Ops'}",
        "create_notification_channel|data: {name: 123}",
        "delete_oncall_override|organization_id: 7, id: 1",
        "delete_status_page|organization_id: 7, data: {name: 'not a body'}",
        "update_contact_method|id: 1, data: {}",
        "verify_contact_method|id: 1, data: {code: 'not-a-code'}",
        "verify_contact_method|id: 1, data: {code: '１２３４５６'}",
        "create_notification_channel|data: {name: 'Ops', channelType: 'email', config: 'secret'}",
        "set_team_members|organization_id: 7, id: 1, data: {userIds: [0]}",
        "set_user_notification_rules|data: {high: []}",
        "set_user_notification_rules|data: {high: [{contactMethodId: 1, delayMInutes: 5}], low: []}",
        "set_user_notification_rules|data: {high: [{contactMethodId: 1, delayMinutes: 121}], low: []}",
        "list_notification_history|data: {pagination: {page: 1, pageSize: 0}}",
        "create_team|organization_id: 7, data: {name: 'Ops', unknown: true}",
        "create_slo|data: {name: 'INP', sliKind: 'metric', sliConfig: {}, targetPercent: 90, windowDays: 30}",
        "create_slo|data: {name: 'Crash free', sliKind: 'session', sliConfig: {}, targetPercent: 100, windowDays: 30}",
        "create_slo|data: {name: 'Crash free', sliKind: 'session', sliConfig: {}, targetPercent: 99.5, windowDays: 14}",
        "update_slo|id: 1, data: {name: 'Crash free', sliKind: 'sessions', sliConfig: {}, targetPercent: 99.5, windowDays: 30}",
        "update_slo|id: 1, data: {name: 'Crash free', sliKind: 'session', sliConfig: {}, targetPercent: 99.5}",
        "preview_slo|data: {sliKind: 'session', sliConfig: {}, name: 'not a preview field'}",
        "get_slo_series|id: 1, data: {fromDate: '2026-01-01T00:00:00Z', toDate: '2026-01-02T00:00:00Z', intervalMinutes: 0}",
        "get_slo_series|id: 1, data: {fromDate: '2026-01-02T00:00:00Z', toDate: '2026-01-01T00:00:00Z'}",
        "get_slo_series|id: 1, data: {fromDate: 'yesterday', toDate: '2026-01-01T00:00:00Z'}",
        "create_slo|data: {name: 'C', sliKind: 'endpoint', sliConfig: {endpoint: 'POST /c', good: 'availability', tags: {env: 'prod'}}, targetPercent: 99, windowDays: 7}",
        "preview_slo|data: {sliKind: 'metric', sliConfig: {metricName: 'q', aggregation: 'max', operator: 'lt', threshold: 100, tag: {queue: 'mail'}}, bucketMinutes: 5}",
        "create_status_page|organization_id: 7, data: {name: 'Acme', slug: 'acme', checkIds: [3], expectedUpdatedAt: '2026-01-01T00:00:00Z'}",
        "create_status_page|organization_id: 7, data: {name: 'Acme', slug: 'acme'}",
        "create_status_page|organization_id: 7, data: {name: 'Acme', slug: 'acme', checkIds: []}",
        "update_status_page|organization_id: 7, id: 3, data: {name: 'Acme', slug: 'acme', checkIds: [3]}",
        "update_status_page|organization_id: 7, id: 3, data: {name: 'Acme', slug: 'acme', checkIds: [3], expectedUpdatedAt: 'invalid'}",
        "update_status_page|organization_id: 7, id: 3, data: {name: 'Acme', slug: 'acme', checkIds: [3.5], expectedUpdatedAt: '2026-01-01T00:00:00Z'}",
        "update_status_page|organization_id: 7, id: 3, data: {name: 'Acme', slug: '', checkIds: [3], expectedUpdatedAt: '2026-01-01T00:00:00Z'}",
        "update_status_page|organization_id: 7, id: 3, data: {name: 'Acme', slug: 'acme', checkIds: [3], isPublic: 'true', expectedUpdatedAt: '2026-01-01T00:00:00Z'}",
    })
    void invalidConfigurationIsNotSent(String tool, String arguments) {
        refused(tool, "{" + PROJECT + ", " + arguments + "}");
        assertTrue(requests.isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "create_notification_channel|data: {name: 'Ops', channelType: 'email', config: {}, enabled: false}",
        "verify_contact_method|id: 1, data: {code: '123456'}",
        "set_user_notification_rules|data: {high: [{id: 2, contactMethodId: 1, delayMinutes: 5}], low: []}",
        "create_slo|data: {name: 'INP', sliKind: 'metric', sliConfig: {metricName: 'inp', aggregation: 'distribution', operator: 'lte', threshold: 200}, targetPercent: 90, windowDays: 30, bucketMinutes: 1}",
        "preview_slo|data: {sliKind: 'metric', sliConfig: {type: 'promql', query: 'sum(up)', operator: 'gt', threshold: 0}, bucketMinutes: 5}",
        "create_status_page|organization_id: 7, data: {name: 'Acme', slug: 'acme', checkIds: [3], isPublic: false, customDomain: ''}",
        "update_status_page|organization_id: 7, id: 3, data: {name: 'Acme', slug: 'acme', checkIds: [3], expectedUpdatedAt: '2026-01-01T00:00:00.123456Z'}",
    })
    void validConfigurationIsSent(String tool, String arguments) throws Exception {
        call(tool, "{" + PROJECT + ", " + arguments + "}");
        assertEquals(1, requests.size());
    }

    @Test
    void aStatusPageShowsAtMostFiftyMonitors() {
        String ids = "1,".repeat(50) + "1";
        assertTrue(refused("create_status_page", "{" + PROJECT + ", organization_id: 7, data: {name: 'A', slug: 'acme', checkIds: [" + ids + "]}}")
                .contains("checkIds must be an array of 1 to 50 monitor IDs"));
    }

    // ---- dashboards -------------------------------------------------------------------------------------------------

    private static final String DASHBOARD = """
            {"schemaVersion":1,"name":"Worker","widgets":[{"id":"queue","title":"Queue","widgetType":"line_chart",\
            "config":{"sources":[{"type":"metric","name":"queue.depth","aggregation":"max"}]}}]}""";

    /** Null when the document is sent. */
    private String dashboardProblem(String document, String mode) throws Exception {
        try {
            call("import_dashboards", "{" + PROJECT + ", mode: '" + mode + "', data: " + document + "}");
            return null;
        } catch (Tool.CallException e) {
            return e.getMessage();
        }
    }

    private void assertDashboard(boolean valid, String document) throws Exception {
        assertEquals(valid, dashboardProblem(document, "create") == null, document);
    }

    @Test
    void dashboardsAreCheckedBeforeTheyAreImported() throws Exception {
        assertDashboard(true, DASHBOARD);
        assertDashboard(true, "{\"schemaVersion\":1,\"dashboards\":[" + DASHBOARD + "]}");
        assertDashboard(true, "{\"name\":\"Empty\",\"widgets\":[]}");
        assertDashboard(false, "{}");
        assertDashboard(false, "{\"name\":\"Missing widgets\"}");
        assertDashboard(false, "{\"schemaVersion\":1,\"dashboards\":[]}");
        assertDashboard(false, DASHBOARD.replace("\"schemaVersion\":1", "\"schemaVersion\":2"));
        assertDashboard(false, DASHBOARD.replace("Worker", " "));
        assertDashboard(false, DASHBOARD.replace("\"title\":\"Queue\"", "\"title\":\" \""));
        assertDashboard(false, DASHBOARD.replace("line_chart", "pie"));
        assertDashboard(false, DASHBOARD.replace("\"type\":\"metric\"", "\"type\":\"sql\""));
        assertDashboard(false, DASHBOARD.replace("queue.depth", ""));
        assertDashboard(false, DASHBOARD.replace("\"max\"", "\"median\""));
        assertDashboard(false, DASHBOARD.replaceAll("\\[\\{\"type.*?}]", "[]"));
        assertDashboard(false, DASHBOARD.replace("Worker", "x".repeat(101)));
        assertTrue(dashboardProblem(DASHBOARD, "replace") != null);
    }

    @Test
    void queriesAreSourcesToo() throws Exception {
        String metric = "{\"type\":\"metric\",\"name\":\"queue.depth\",\"aggregation\":\"max\"}";
        assertDashboard(true, DASHBOARD.replace(metric, "{\"type\":\"promql\",\"query\":\"up\"}"));
        assertDashboard(true, DASHBOARD.replace(metric, "{\"type\":\"logql\",\"query\":\"sum(x)\"}"));
        assertDashboard(true, DASHBOARD.replace(metric, "{\"type\":\"traceql\",\"instant\":true,\"query\":\"{}\"}"));
        assertDashboard(false, DASHBOARD.replace(metric, "{\"type\":\"traceql\",\"instant\":\"true\",\"query\":\"{}\"}"));
        assertDashboard(false, DASHBOARD.replace(metric, "{\"type\":\"promql\",\"query\":\" \"}"));
        assertTrue(dashboardProblem(DASHBOARD.replace(metric, "{\"type\":\"promql\",\"query\":\"up\"}").replace("line_chart", "rating_bar"), "create")
                .contains("metric sources only"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "timeframe: '30m'", "timeframe: 'last42h'", "timeframe: '731d', expires_in_days: 90", "theme: 'light', tag_filters: {account_id: 'acme'}",
    })
    void shareLinksTakeATimeframeOrFilters(String options) {
        answer = "{\"token\":\"t\",\"embedPath\":\"/embed/dashboard\"}";
        assertDoesNotThrow(() -> call("create_dashboard_embed", "{" + PROJECT + ", id: 1, " + options + "}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "timeframe: 'week'", "timeframe: '0d'", "timeframe: '-1h'", "from: '2026-11-01T00:00:00Z'",
        "timeframe: '7d', from: '2026-11-01T00:00:00Z', to: '2026-11-01T01:00:00Z'",
        "from: '2026-11-01T01:00:00Z', to: '2026-11-01T00:00:00Z'", "expires_in_days: 91", "theme: 'sepia'",
        "tag_filters: {account_id: ''}", "tag_filters: {__name__: 'orders'}",
    })
    void otherShareLinksAreRefused(String options) {
        refused("create_dashboard_embed", "{" + PROJECT + ", id: 1, " + options + "}");
        assertTrue(requests.isEmpty());
    }

    // ---- time ranges --------------------------------------------------------------------------------------------------

    @ParameterizedTest
    @CsvSource({"1h,PT1H", "24h,PT24H", "7d,PT168H", "1d,PT24H", "30m,PT30M", "0s,PT0S", "'',PT1H"})
    void sinceReachesBackFromNow(String since, Duration length) throws Exception {
        TimeRangeIn.Window window = new TimeRangeIn(since, "", "").resolve();
        assertEquals(length, Duration.between(window.from(), window.to()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0d", "-1d", "7days", "7D", "7d2h", "d", "notaduration", "-1h", "1", "1w"})
    void otherDurationsAreRefused(String since) {
        assertThrows(ToolException.class, () -> new TimeRangeIn(since, "", "").resolve());
    }

    @ParameterizedTest
    @CsvSource({
        "1h,2026-05-13T00:00:00Z,''", "'',2026-05-13T00:00:00Z,''", "'','',2026-05-13T23:59:59Z", "'',not-a-date,2026-05-13T23:59:59Z",
        "'',2026-05-13T00:00:00Z,not-a-date", "'',2026-05-13T23:59:59Z,2026-05-13T00:00:00Z",
    })
    void conflictingRangesAreRefused(String since, String from, String to) {
        assertThrows(ToolException.class, () -> new TimeRangeIn(since, from, to).resolve());
    }
}
