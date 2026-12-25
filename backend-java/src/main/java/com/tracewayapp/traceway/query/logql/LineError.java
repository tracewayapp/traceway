package com.tracewayapp.traceway.query.logql;

/** The {@code __error__} values Loki uses, which queries filter on. */
enum LineError {
    JSON("JSONParserErr"), LOGFMT("LogfmtParserErr"), LABEL_FILTER("LabelFilterErr"), TEMPLATE("TemplateFormatErr"),
    SAMPLE("SampleExtractionErr");

    final String label;

    LineError(String label) {
        this.label = label;
    }
}
