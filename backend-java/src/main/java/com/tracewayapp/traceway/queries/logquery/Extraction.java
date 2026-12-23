package com.tracewayapp.traceway.queries.logquery;

/** A label a parser reads: {@code | json name="expression"}. @param expression the JSON path or logfmt key */
record Extraction(String name, String expression) {}
