package com.tracewayapp.traceway.query.logql;

import com.google.re2j.Matcher;
import com.tracewayapp.traceway.query.text.QueryRegex;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** {@code | regexp}: the named groups of a regular expression, in the order they are written. */
record RegexpParser(QueryRegex regex, List<Map.Entry<String, Integer>> groups) implements Stage {
    static RegexpParser of(QueryRegex regex) {
        return new RegexpParser(regex, regex.pattern().namedGroups().entrySet().stream()
            .sorted(Comparator.comparingInt(Map.Entry::getValue)).toList());
    }

    @Override
    public boolean exposesLine() {
        return true;
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        Matcher match = regex.pattern().matcher(line);
        if (match.find()) {
            for (Map.Entry<String, Integer> group : groups) {
                String value = match.group(group.getValue());
                labels.extract(group.getKey(), value == null ? "" : value);
            }
        }
        return line;
    }
}
