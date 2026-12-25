package com.tracewayapp.traceway.query.logql;

import com.tracewayapp.traceway.query.promql.labels.Matcher;

/** A label of {@code | drop} or {@code | keep}. @param matcher its value has to match, null for any value */
record LabelItem(String name, Matcher matcher) {
    boolean matches(String value) {
        return matcher == null || matcher.matches(value);
    }
}
