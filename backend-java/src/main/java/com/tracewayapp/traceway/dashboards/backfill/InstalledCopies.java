package com.tracewayapp.traceway.dashboards.backfill;

import com.fasterxml.jackson.core.type.TypeReference;
import com.tracewayapp.traceway.dashboards.DashboardModels.Dashboard;
import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardTemplate;
import com.tracewayapp.traceway.dashboards.DashboardModels.Widget;
import com.tracewayapp.traceway.dashboards.DashboardRepository;
import com.tracewayapp.traceway.dashboards.DashboardTemplateRepository;
import com.tracewayapp.traceway.dashboards.Definitions;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.json.RawJson;
import java.io.IOException;
import java.util.List;
import java.util.TreeMap;
import org.jdbi.v3.core.Handle;

/** Bringing the dashboards installed from a template up to what the template is now. */
final class InstalledCopies {
    private InstalledCopies() {}

    @FunctionalInterface
    interface Upgrade {
        /** The widgets a dashboard should have. */
        List<Widget> apply(List<Widget> installed) throws IOException;
    }

    @FunctionalInterface
    interface Preparation {
        Upgrade from(List<Widget> template) throws IOException;
    }

    /** Answers how many dashboards changed; without the template there is nothing to follow. */
    static int upgrade(Handle tx, String templateKey, Preparation preparation) throws IOException {
        DashboardTemplate template = DashboardTemplateRepository.get().findByKey(tx, templateKey).orElse(null);
        if (template == null) {
            return 0;
        }
        Upgrade upgrade = preparation.from(Definitions.parse(template.definition()).widgets());
        int changed = 0;
        for (Dashboard dashboard : DashboardRepository.get().findByTemplate(tx, templateKey)) {
            List<Widget> installed = Definitions.parse(dashboard.definition()).widgets();
            RawJson definition = Definitions.write(upgrade.apply(installed));
            if (!definition.equals(Definitions.write(installed))) {
                DashboardRepository.get().update(tx, dashboard.edited(dashboard.name(), dashboard.description(), definition));
                changed++;
            }
        }
        return changed;
    }

    /** The sources of a widget as they are stored, null when it has none. */
    static RawJson sources(Widget widget) throws IOException {
        TreeMap<String, RawJson> config = config(widget);
        return config == null ? null : config.get("sources");
    }

    static Widget withSources(Widget widget, RawJson sources) throws IOException {
        TreeMap<String, RawJson> config = config(widget);
        config.put("sources", sources);
        return new Widget(widget.id(), widget.title(), widget.widgetType(), RawJson.of(config));
    }

    private static TreeMap<String, RawJson> config(Widget widget) throws IOException {
        return widget.config() == null ? null
                : GoJson.decode(widget.config().bytes(), new TypeReference<TreeMap<String, RawJson>>() {});
    }
}
