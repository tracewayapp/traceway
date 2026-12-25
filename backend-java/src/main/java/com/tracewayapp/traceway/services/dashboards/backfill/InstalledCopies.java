package com.tracewayapp.traceway.services.dashboards.backfill;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Dashboard;
import com.tracewayapp.traceway.models.dashboards.DashboardTemplate;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.repositories.transactional.DashboardRepository;
import com.tracewayapp.traceway.repositories.transactional.DashboardTemplateRepository;
import com.tracewayapp.traceway.services.dashboards.Definitions;
import java.io.IOException;
import java.util.List;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;

/** Bringing the dashboards installed from a template up to what the template is now. */
@Service
class InstalledCopies {
    private final DashboardTemplateRepository dashboardTemplateRepository;
    private final DashboardRepository dashboardRepository;

    InstalledCopies(DashboardTemplateRepository dashboardTemplateRepository, DashboardRepository dashboardRepository) {
        this.dashboardTemplateRepository = dashboardTemplateRepository;
        this.dashboardRepository = dashboardRepository;
    }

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
    int upgrade(String templateKey, Preparation preparation) throws IOException {
        DashboardTemplate template = dashboardTemplateRepository.findByKey(templateKey).orElse(null);
        if (template == null) {
            return 0;
        }
        Upgrade upgrade = preparation.from(Definitions.parse(template.definition()).widgets());
        int changed = 0;
        for (Dashboard dashboard : dashboardRepository.findByTemplate(templateKey)) {
            List<Widget> installed = Definitions.parse(dashboard.definition()).widgets();
            RawJson definition = Definitions.write(upgrade.apply(installed));
            if (!definition.equals(Definitions.write(installed))) {
                dashboardRepository.update(dashboard.edited(dashboard.name(), dashboard.description(), definition));
                changed++;
            }
        }
        return changed;
    }

    /** The sources of a widget as they are stored, null when it has none. */
    static RawJson sources(Widget widget) {
        TreeMap<String, RawJson> config = config(widget);
        return config == null ? null : config.get("sources");
    }

    static Widget withSources(Widget widget, RawJson sources) {
        TreeMap<String, RawJson> config = config(widget);
        config.put("sources", sources);
        return new Widget(widget.id(), widget.title(), widget.widgetType(), RawJson.of(config));
    }

    private static TreeMap<String, RawJson> config(Widget widget) {
        return widget.config() == null ? null
                : Json.decode(widget.config().bytes(), new TypeReference<TreeMap<String, RawJson>>() {});
    }
}
