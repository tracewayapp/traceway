package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnTelemetryStores;
import com.tracewayapp.traceway.controllers.TelemetryDatabase;
import com.tracewayapp.traceway.models.telemetry.Endpoint;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.SessionUpsert;
import com.tracewayapp.traceway.models.telemetry.Span;
import com.tracewayapp.traceway.models.telemetry.search.AttributeFilter;
import com.tracewayapp.traceway.models.telemetry.search.FieldCondition;
import com.tracewayapp.traceway.models.telemetry.search.FieldOperator;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.LogField;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.models.telemetry.search.SearchField;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.SpanField;
import com.tracewayapp.traceway.models.telemetry.search.SpanSearch;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The scenarios of {@code filter_suggestions_test.go}: suggestions, and the operators on built-in fields. */
@OnTelemetryStores
class SuggestionsTest {
    private static final FilterSuggestion ANYTHING = new FilterSuggestion("", "", "");
    private static final Page.Request PAGE = new Page.Request(1, 5);

    private final UUID project = UUID.randomUUID();
    private final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private final Window window = new Window(project, now.minusSeconds(3600), now.plusSeconds(3600));
    private final Storage storage;
    private TelemetryDatabase database;

    SuggestionsTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void open(@TempDir Path dir) {
        database = new TelemetryDatabase(dir, storage);
    }

    @AfterEach
    void close() {
        database.close();
    }

    private LogRecord log(UUID owner, Instant at, String name, int severity, Map<String, String> resource, Map<String, String> attributes) {
        return new LogRecord(UUID.randomUUID(), owner, at, name, name, 0, "", severity, name, "checkout", "", resource, "", name, "",
                Map.of(), attributes);
    }

    @SafeVarargs
    private LogSearch logs(int minSeverity, FieldCondition<LogField>... fields) {
        return new LogSearch(List.of(project), window.from(), window.to(), "", "body", minSeverity, "", List.of(fields), List.of());
    }

    private static FilterSuggestion valuesOf(String key, String search) {
        return new FilterSuggestion(key, "", search);
    }

    private static FilterSuggestion ofField(String field, String search) {
        return new FilterSuggestion("", field, search);
    }

    @Test
    void ofLogsFollowTheSearch() {
        List<String> cities = List.of("Berlin", "Bern", "Berlin", "Beijing", "Beirut", "Boston");
        List<LogRecord> logs = new ArrayList<>();
        for (int i = 0; i < cities.size(); i++) {
            logs.add(log(i == 3 ? UUID.randomUUID() : project, i == 4 ? now.minusSeconds(3 * 3600) : now, "svc", i == 1 ? 9 : 17,
                    Map.of("env", "test"), Map.of("city.id", cities.get(i))));
        }
        database.parts.get(LogRecordRepository.class).insert(logs);
        LogReads reads = database.parts.get(LogReads.class);
        assertEquals(List.of("log.city.id", "resource.env"), reads.suggest(logs(17), ANYTHING));
        assertEquals(List.of("Berlin", "Boston"), reads.suggest(logs(17), valuesOf("log.city.id", "")));
        assertEquals(List.of("Berlin"), reads.suggest(logs(17), valuesOf("log.city.id", "BE")));
        assertEquals(List.of("svc"), reads.suggest(logs(17), ofField("serviceName", "")));
        for (FilterSuggestion unknown : List.of(ofField("body", ""), valuesOf("city.id", ""), valuesOf("log.", ""),
                new FilterSuggestion("log.city.id", "serviceName", ""))) {
            assertThrows(UnknownSuggestionException.class, () -> reads.suggest(logs(17), unknown), unknown.toString());
        }
    }

    @Test
    void ofTheOtherLists() {
        database.parts.get(SpanRepository.class).insertNative(List.of(new SpanWrite(project, "01".repeat(16), "02".repeat(8), "",
                "SELECT", now, 1000, 3, 0, "api", "", Map.of("db.name", "shop"), null, null)));
        SpanReads spans = database.parts.get(SpanReads.class);
        assertEquals(List.of("shop"), spans.suggest(spans("", List.of()), valuesOf("db.name", "")));
        assertEquals(List.of("api"), spans.suggest(spans("", List.of()), ofField("service", "")));
        assertEquals(List.of(), spans.suggest(spans("no such operation", List.of()), ANYTHING));

        String key = "odd.\"key";
        Map<String, String> attributes = Map.of(key, "literal%_value", "user.id", "u1");
        database.parts.get(SessionRepository.class).upsert(List.of(new SessionUpsert(UUID.randomUUID(), project, now, null, 0, "",
                attributes, "", "", "")));
        database.parts.get(EndpointRepository.class).insert(List.of(new Endpoint(UUID.randomUUID(), project, "GET /shop", 1000, now,
                200, 0, "", attributes, "", "", "01".repeat(16), "03".repeat(8), "", false, true)));
        List<AttributeFilter> user = List.of(new AttributeFilter("user.id", "u1", false, false));
        List<AttributeFilter> other = List.of(new AttributeFilter("user.id", "u2", false, false));
        FilterSuggestion wanted = valuesOf(key, "%_");
        SessionReads sessions = database.parts.get(SessionReads.class);
        assertEquals(List.of("literal%_value"), sessions.suggest(window, "", user, wanted));
        assertEquals(List.of(), sessions.suggest(window, "", other, wanted));
        EndpointReads endpoints = database.parts.get(EndpointReads.class);
        assertEquals(List.of("literal%_value"), endpoints.suggest(window, "GET /shop", "", user, wanted));
        assertEquals(List.of(), endpoints.suggest(window, "other", "", user, wanted));
    }

    private SpanSearch spans(String name, List<FieldCondition<SpanField>> fields) {
        return new SpanSearch(project, window.from(), window.to(), name, "", 0, 0, fields, List.of());
    }

    private static <F extends SearchField> FieldCondition<F> where(F field, String operator, Object value) {
        return new FieldCondition<>(field, FieldOperator.of(operator).orElseThrow(), value);
    }

    @SafeVarargs
    private void finds(List<String> services, FieldCondition<LogField>... fields) {
        LogReads reads = database.parts.get(LogReads.class);
        LogSearch search = logs(0, fields);
        assertEquals(services.size(), reads.search(search, PAGE, new SortOrder("", "")).total(), search.toString());
        assertEquals(services.size(), reads.histogram(search, 60).stream().mapToLong(LogHistogram.Counted::count).sum());
        assertEquals(services, reads.suggest(search, ofField("scopeName", "")), search.toString());
    }

    @Test
    void operatorsNarrowLogs() {
        List<LogRecord> logs = Stream.of("worker", "payments", "payments-api", "api")
                .map(name -> log(project, now, name, 17, Map.of(), Map.of())).toList();
        database.parts.get(LogRecordRepository.class).insert(logs);
        finds(List.of("payments"), where(LogField.SERVICE, "", "payments"));
        finds(List.of("payments"), where(LogField.SERVICE, "=", "payments"));
        finds(List.of("api", "payments-api", "worker"), where(LogField.SERVICE, "!=", "payments"));
        finds(List.of("payments", "payments-api"), where(LogField.SERVICE, "~=", "PAY"));
        finds(List.of("api", "worker"), where(LogField.SERVICE, "!~=", "PAY"));
        finds(List.of("api", "payments", "payments-api", "worker"), where(LogField.SERVICE, "!~=", "%_"));
        finds(List.of("worker"), where(LogField.SCOPE, "!~=", "pay"), where(LogField.SPAN, "!=", "payments-api"),
                where(LogField.BODY, "!=", "api"), where(LogField.TRACE, "!=", "payments"), where(LogField.SERVICE, "!=", "api"));
        finds(List.of("payments"), where(LogField.SERVICE, "~=", "PAY"), where(LogField.SERVICE, "!~=", "api"));
        finds(List.of(), where(LogField.SERVICE, "=", "api"), where(LogField.SERVICE, "=", "worker"));
        assertEquals(List.of("api", "payments-api"), database.parts.get(LogReads.class).suggest(logs(0), ofField("serviceName", "api")),
                "the shortest match comes first");
    }

    @Test
    void operatorsNarrowSpans() {
        String trace = "0a".repeat(16);
        database.parts.get(SpanRepository.class).insertNative(List.of(
                span(trace, 1, "GET /users", 2, 0, "api"), span(trace, 2, "SELECT users", 3, 2, "api"),
                span("0b".repeat(16), 3, "process job", 5, 2, "worker")));
        spansFound(List.of("process job"), where(SpanField.SERVICE, "!=", "api"));
        spansFound(List.of("process job"), where(SpanField.SERVICE, "~=", "OR"));
        spansFound(List.of("process job"), where(SpanField.TRACE, "!=", trace));
        spansFound(List.of("GET /users"), where(SpanField.KIND, "!=", 3), where(SpanField.STATUS, "!=", 2));
        spansFound(List.of("SELECT users"), where(SpanField.SERVICE, "!=", "worker"), where(SpanField.SERVICE, "!=", "other"),
                where(SpanField.KIND, "!=", 2), where(SpanField.KIND, "!=", 5), where(SpanField.STATUS, "", 2),
                where(SpanField.TRACE, "=", trace));
        spansFound(List.of(), where(SpanField.SERVICE, "", "api"), where(SpanField.SERVICE, "=", "worker"));
    }

    private SpanWrite span(String trace, int id, String name, int kind, int status, String service) {
        return new SpanWrite(project, trace, "%016x".formatted(id), "", name, now.plusSeconds(id), 1000, kind, status, service, "",
                Map.of(), null, null);
    }

    @SafeVarargs
    private void spansFound(List<String> names, FieldCondition<SpanField>... fields) {
        Page<Span> found = database.parts.get(SpanReads.class).search(spans("", List.of(fields)), "start_time asc", PAGE);
        assertEquals(names, found.rows().stream().map(Span::name).toList(), List.of(fields).toString());
        assertEquals(names.size(), found.total());
    }

    @Test
    void countsTheLogsOfEachProject() {
        UUID other = UUID.randomUUID();
        database.parts.get(LogRecordRepository.class).insert(List.of(log(project, now, "svc", 9, Map.of(), Map.of()),
                log(project, now, "svc", 17, Map.of(), Map.of()), log(other, now, "svc", 17, Map.of(), Map.of()),
                log(UUID.randomUUID(), now, "svc", 17, Map.of(), Map.of())));
        LogReads reads = database.parts.get(LogReads.class);
        List<UUID> projects = List.of(project, other);
        assertEquals(Map.of(project, 2L, other, 1L), reads.countByProject(logs(9).in(projects)));
        assertEquals(Map.of(project, 1L, other, 1L), reads.countByProject(logs(17).in(projects)));
    }
}
