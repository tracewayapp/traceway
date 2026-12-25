package com.tracewayapp.traceway.services.notifications;

import com.tracewayapp.traceway.app.Parts;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.controllers.OnEmbeddedStores;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.notifications.NotificationMessage;
import com.tracewayapp.traceway.models.notifications.NotificationRule;
import com.tracewayapp.traceway.models.telemetry.HistogramCell;
import com.tracewayapp.traceway.models.telemetry.histogram.Histogram;
import com.tracewayapp.traceway.repositories.telemetry.MetricHistogramRepository;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Metric rules over distributions. */
@OnEmbeddedStores
@ExtendWith(ClosesDatabases.class)
class HistogramRulesTest {
    private static final String LCP = "browser.web_vital.lcp";
    private TestServer server;
    private Parts parts;
    private final Storage storage;
    private int channel;

    HistogramRulesTest(Storage storage) {
        this.storage = storage;
    }

    @BeforeEach
    void start(@TempDir Path dir) throws Exception {
        server = new TestServer(storage, dir, Map.of());
        parts = server.parts;
        channel = server.channel("slack", "{\"webhookUrl\":\"https://hooks.example.com/x\"}");
    }

    private void observe(String metric, Instant at, Map<String, String> dims, double value, int n) {
        Histogram h = new Histogram();
        for (int i = 0; i < n; i++) {
            h.observe(value, 1);
        }
        parts.get(MetricHistogramRepository.class).insertCells(
                List.of(new HistogramCell(server.project, metric, at.truncatedTo(ChronoUnit.MINUTES), dims, h)));
    }

    private void release(String version, Duration firstSeen, double value, int recent) {
        observe(LCP, Instant.now().minus(firstSeen), Map.of("service.version", version), value, 5);
        if (recent > 0) {
            observe(LCP, Instant.now().minus(Duration.ofMinutes(30)), Map.of("service.version", version), value, recent);
        }
    }

    private List<NotificationMessage> threshold(String rest) throws Exception {
        return server.evaluate(server.rule(channel, "metric_threshold", 1,
                "{\"metricName\":\"" + LCP + "\",\"lookbackMinutes\":15," + rest + "}"), server.project).messages();
    }

    private NotificationRule comparison(String rest) {
        return server.rule(channel, "metric_release_regression", 60, "{\"metricName\":\"" + LCP + "\"" + rest + "}");
    }

    private List<NotificationMessage> evaluate(NotificationRule rule) throws Exception {
        return server.evaluate(rule, server.project).messages();
    }

    @Test
    void thresholdsReadDistributions() throws Exception {
        Instant at = Instant.now().minus(Duration.ofMinutes(5));
        observe(LCP, at, Map.of("url.path", "/checkout"), 1500, 80);
        observe(LCP, at, Map.of("url.path", "/checkout"), 6000, 20);
        observe(LCP, at, Map.of("url.path", "/rare"), 9000, 3);
        // Still filling: the last two minutes are not judged yet.
        observe(LCP, Instant.now(), Map.of("url.path", "/checkout"), 60000, 500);
        String over4s = "\"operator\":\"gt\",\"thresholdValue\":4000";
        String rare = ",\"tags\":{\"url.path\":\"/rare\"}";
        assertEquals(0, threshold("\"aggregation\":\"p75\"," + over4s).size());
        assertEquals(1, threshold("\"aggregation\":\"p95\"," + over4s).size());
        assertEquals(1, threshold("\"aggregation\":\"good_ratio\",\"operator\":\"lt\",\"thresholdValue\":85").size());
        assertEquals(0, threshold("\"aggregation\":\"good_ratio\",\"goodThreshold\":7000,\"operator\":\"lt\",\"thresholdValue\":75,"
                + "\"tags\":{\"url.path\":\"/checkout\"}").size());
        assertEquals(1, threshold("\"aggregation\":\"count\",\"operator\":\"gte\",\"thresholdValue\":103").size());
        assertEquals(0, threshold("\"aggregation\":\"p75\"," + over4s + rare).size());
        assertEquals(1, threshold("\"aggregation\":\"p75\",\"minCount\":1," + over4s + rare).size());
        assertEquals(1, threshold("\"aggregation\":\"max\",\"operator\":\"gte\",\"thresholdValue\":9000" + rare).size());
    }

    @Test
    void comparesTheNewestRelease() throws Exception {
        release("4.0.0", Duration.ofDays(6), 1700, 40);
        release("4.1.0", Duration.ofDays(3), 1800, 400);
        release("4.2.0", Duration.ofHours(2), 2600, 150);
        NotificationRule rule = comparison("");
        NotificationMessage m = evaluate(rule).getFirst();
        assertTrue(m.subject().contains("4.2.0") && m.subject().contains(LCP), m.subject());
        assertTrue(m.body().contains("than release 4.1.0"), m.body());
        assertEquals(List.of(), evaluate(rule));
        assertEquals(List.of(), evaluate(comparison(",\"thresholdPercent\":60")));
        assertEquals(List.of(), evaluate(comparison(",\"minCount\":1000")));
        release("4.3.0", Duration.ofHours(1), 4000, 150);
        assertTrue(evaluate(rule).getFirst().subject().contains("4.3.0"));
        assertEquals(List.of(), evaluate(rule));
    }

    @Test
    void versionsTellReleasesOfTheSameHourApart() throws Exception {
        Instant hour = Instant.now().minus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.HOURS).minus(Duration.ofHours(1));
        String inp = "browser.web_vital.inp";
        observe(inp, hour.plus(Duration.ofMinutes(5)), Map.of("service.version", "4.9.0"), 60, 200);
        observe(inp, hour.plus(Duration.ofMinutes(20)), Map.of("service.version", "4.10.0"), 700, 200);
        NotificationRule rule = server.rule(channel, "metric_release_regression", 60, "{\"metricName\":\"" + inp + "\"}");
        assertTrue(evaluate(rule).getFirst().subject().contains("Release 4.10.0"));
        assertEquals(1, ReleaseRegression.compareVersions("v1.10", "1.9.9-beta"));
        assertEquals(0, ReleaseRegression.compareVersions("1.2", "1.2.0"));
        assertEquals(0, ReleaseRegression.compareVersions("main", "1.2.0"));
    }

    @Test
    void aDifferentDeviceMixIsNoRegression() throws Exception {
        mix("5.0.0", "desktop", 4 * 24 * 60, 1200, 5);
        mix("5.0.0", "desktop", 30, 1200, 900);
        mix("5.0.0", "phone", 30, 3000, 300);
        mix("5.1.0", "phone", 90, 3000, 5);
        mix("5.1.0", "phone", 30, 3000, 380);
        mix("5.1.0", "desktop", 30, 1200, 20);
        assertEquals(List.of(), evaluate(comparison("")));
        mix("5.1.0", "phone", 20, 4400, 3000);
        String body = evaluate(comparison("")).getFirst().body();
        assertTrue(body.contains("5.1.0") && body.contains("5.0.0") && body.contains("same mix"), body);
        NotificationRule segments = comparison(",\"groupBy\":[\"device.form_factor\"]");
        List<NotificationMessage> found = evaluate(segments);
        assertEquals(1, found.size());
        assertTrue(found.getFirst().subject().contains("{device.form_factor=phone}"));
        assertEquals(List.of(), evaluate(segments));
    }

    private void mix(String version, String formFactor, int minutesAgo, double value, int n) {
        observe(LCP, Instant.now().minus(Duration.ofMinutes(minutesAgo)),
                Map.of("service.version", version, "device.form_factor", formFactor, "os.name", "Android"), value, n);
    }

    @Test
    void chanceAloneIsNoRegression() throws Exception {
        observe(LCP, Instant.now().minus(Duration.ofDays(3)), Map.of("service.version", "6.0.0"), 1800, 5);
        spread("6.0.0", 40, 12);
        spread("6.1.0", 30, 20);
        ReleaseRegression.Config cfg = RawJson.decode(new RawJson("{\"metricName\":\"" + LCP + "\"}"), ReleaseRegression.Config.class);
        ReleaseRegression.Mix raw = ReleaseRegression.mix(parts.get(ReleaseRegression.class).compare(cfg, server.project, Instant.now()));
        assertTrue(raw.newest().quantile(0.75) > raw.previous().quantile(0.75) * 1.1);
        assertEquals(List.of(), evaluate(comparison(",\"thresholdPercent\":10")));
    }

    private void spread(String version, int minutesAgo, int slow) {
        double[] values = {800, 1200, 1800, 2600, 3800, 5600};
        for (int i = 0; i < values.length; i++) {
            observe(LCP, Instant.now().minus(Duration.ofMinutes(minutesAgo)), Map.of("service.version", version), values[i],
                    i >= 4 ? slow : 20);
        }
    }

    @Test
    void samplingDoesNotBypassTheMinimumCount() throws Exception {
        Histogram h = new Histogram();
        h.observe(5000, 1000);
        assertNull(Distributions.value(h, MetricSeries.config(
                new RawJson("{\"metricName\":\"" + LCP + "\",\"aggregation\":\"p75\",\"minCount\":10}"))));
        assertNull(ReleaseRegression.regressed(new ReleaseRegression.Config(LCP, "p75", 20, 10, 180, null, null), "", h, h));
    }
}
