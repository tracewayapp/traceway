package com.tracewayapp.traceway.dto.prometheus;

import com.tracewayapp.traceway.query.api.ResultJson;
import com.tracewayapp.traceway.query.promql.engine.QueryValue;

/** The result of a query and its kind, such as {@code matrix}. */
public record PrometheusQueryData(String resultType, ResultJson result) {
    public static PrometheusQueryData of(QueryValue value) {
        return new PrometheusQueryData(value.type().toString(), new ResultJson(value));
    }
}
