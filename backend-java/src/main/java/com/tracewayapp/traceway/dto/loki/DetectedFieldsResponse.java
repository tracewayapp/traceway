package com.tracewayapp.traceway.dto.loki;

import com.tracewayapp.traceway.query.logql.DetectedField;
import java.util.List;

/** The fields found in the lines of a query. */
public record DetectedFieldsResponse(List<DetectedField> fields, int limit) {
    public static DetectedFieldsResponse of(List<DetectedField> fields) {
        return new DetectedFieldsResponse(fields, fields.size());
    }
}
