package com.tracewayapp.traceway.services.dashboards.backfill;

import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.services.dashboards.Definitions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebPerformanceDashboardsTest {
    private List<Widget> seeded;
    private List<Widget> current;

    @BeforeEach
    void read() throws Exception {
        seeded = Definitions.withIds(Templates.of("0086_seed_template_browser_performance.up.sql"));
        current = Templates.of("0087_update_template_browser_performance.up.sql");
    }

    @Test
    void theOriginalsMatchTheSeedMigration() {
        assertEquals(13, seeded.size());
        for (Widget w : seeded) {
            assertTrue(WebPerformanceDashboards.isOriginal(w), w.title());
        }
    }

    @Test
    void anUneditedDashboardBecomesTheCurrentTemplate() {
        List<Widget> upgraded = WebPerformanceDashboards.upgrade(seeded, current);
        Map<String, Widget> widgets = Templates.byTitle(upgraded);
        assertEquals(current.stream().map(Widget::title).toList(), upgraded.stream().map(Widget::title).toList());
        assertEquals("rating_bar", widgets.get("LCP Ratings").widgetType());
        assertEquals("breakdown_table", widgets.get("Route Change Duration by Page").widgetType());
        assertFalse(widgets.containsKey("Poor LCP Page Views"));
        assertTrue(upgraded.stream().noneMatch(w -> w.id().isEmpty()));

        Map<String, Widget> before = Templates.byTitle(seeded);
        assertEquals(before.get("Poor LCP Page Views").id(), widgets.get("LCP Ratings").id());
        for (Widget old : seeded) {
            Widget successor = widgets.get(old.title().replace(" (ms)", ""));
            if (successor != null) {
                assertEquals(old.id(), successor.id(), old.title());
            }
        }
        assertEquals(upgraded, WebPerformanceDashboards.upgrade(upgraded, current));
    }

    @Test
    void anEditedDashboardKeepsWhatTheUserChanged() {
        RawJson edited = new RawJson("""
                {"sources":[{"type":"metric","name":"browser.web_vital.inp","aggregation":"max"}],"showLegend":true}""");
        List<Widget> installed = new ArrayList<>();
        for (Widget w : seeded) {
            installed.add(switch (w.title()) {
                case "Interaction to Next Paint (ms)" -> new Widget(w.id(), w.title(), w.widgetType(), edited);
                case "Long Tasks" -> new Widget(w.id(), "Blocks", w.widgetType(), w.config());
                default -> w;
            });
        }
        installed.add(new Widget("w_mine", "Checkout", "line_chart", new RawJson("""
                {"sources":[{"type":"metric","name":"checkout.duration","aggregation":"avg"}]}""")));

        List<Widget> upgraded = WebPerformanceDashboards.upgrade(installed, current);
        assertEquals(installed.stream().map(Widget::id).toList(), upgraded.stream().map(Widget::id).toList());
        Map<String, Widget> before = Templates.byTitle(installed);
        Map<String, Widget> widgets = Templates.byTitle(upgraded);
        Widget lcp = widgets.get("Largest Contentful Paint");
        assertEquals(before.get("Largest Contentful Paint (ms)").id(), lcp.id());
        assertTrue(lcp.config().text().contains("\"aggregation\":\"p75\""));
        Widget ratings = widgets.get("LCP Ratings");
        assertEquals(before.get("Poor LCP Page Views").id(), ratings.id());
        assertEquals("rating_bar", ratings.widgetType());
        for (String kept : List.of("Interaction to Next Paint (ms)", "Blocks", "Checkout")) {
            assertEquals(before.get(kept), widgets.get(kept));
        }
    }
}
