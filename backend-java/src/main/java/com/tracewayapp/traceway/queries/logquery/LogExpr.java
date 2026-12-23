package com.tracewayapp.traceway.queries.logquery;

import com.tracewayapp.traceway.queries.promql.labels.Matcher;
import java.util.List;

/**
 * A stream selector and the pipeline its lines go through.
 *
 * @param unwrap only inside a range aggregation, else null; {@code afterUnwrap} are the filters behind it
 */
public record LogExpr(List<Matcher> matchers, List<Stage> stages, Unwrap unwrap, List<LabelFilter> afterUnwrap) {
    static LogExpr selecting(List<Matcher> matchers) {
        return new LogExpr(matchers, List.of(), null, List.of());
    }

    /** The line as the pipeline leaves it, null when a filter drops it. */
    String process(LogLine line, LineLabels labels) {
        String text = line.body();
        for (Stage stage : stages) {
            text = stage.apply(text, line.nanos(), labels);
            if (text == null) {
                return null;
            }
        }
        return text;
    }

    /**
     * Whether a filter searches the text of lines. Parsing for display alone does not, but once a parser or template can put
     * it into labels, a later label filter searches it like a line filter.
     */
    boolean searchesLines() {
        boolean exposed = false;
        for (Stage stage : stages) {
            if (stage instanceof LineFilter || exposed && stage instanceof LabelFilter) {
                return true;
            }
            exposed |= stage.exposesLine();
        }
        return exposed && !afterUnwrap.isEmpty();
    }
}
