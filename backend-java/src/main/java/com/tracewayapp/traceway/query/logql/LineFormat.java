package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.template.Template;
import com.tracewayapp.traceway.query.template.TemplateException;

/** {@code | line_format}: a line rendered from the labels. */
record LineFormat(String text, Template template, LogTemplates templates) implements Stage {
    static LineFormat parse(String text) {
        LogTemplates templates = new LogTemplates();
        return new LineFormat(text, templates.parse(text), templates);
    }

    @Override
    public boolean exposesLine() {
        return text.contains("__line__");
    }

    @Override
    public String apply(String line, long nanos, LineLabels labels) {
        try {
            return templates.render(template, line, nanos, labels.values());
        } catch (TemplateException e) {
            labels.fail(LineError.TEMPLATE, e.getMessage());
            return line;
        }
    }
}
