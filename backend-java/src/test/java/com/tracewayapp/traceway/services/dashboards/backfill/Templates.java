package com.tracewayapp.traceway.services.dashboards.backfill;

import com.tracewayapp.traceway.db.ResourceFiles;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.dashboards.Widget;
import com.tracewayapp.traceway.services.dashboards.Definitions;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The versions of the dashboard templates, read from the migrations that seed and update them. */
final class Templates {
    private static final Pattern DEFINITION = Pattern.compile("'(\\{\"schemaVersion.*})'");

    private Templates() {}

    static List<Widget> of(String migration) throws Exception {
        String sql = new String(ResourceFiles.read("migrations/sqlite/" + migration), StandardCharsets.UTF_8);
        Matcher definition = DEFINITION.matcher(sql);
        if (!definition.find()) {
            throw new IllegalArgumentException("no definition in " + migration);
        }
        return Definitions.parse(new RawJson(definition.group(1))).widgets();
    }

    static Map<String, Widget> byTitle(List<Widget> widgets) {
        return widgets.stream().collect(Collectors.toMap(Widget::title, Function.identity()));
    }
}
