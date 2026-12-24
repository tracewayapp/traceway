package com.tracewayapp.traceway.queries.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.queries.promql.engine.QueryValue;
import com.tracewayapp.traceway.queries.promql.engine.Sample;
import com.tracewayapp.traceway.queries.promql.labels.Labels;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ResultJsonTest {
    private static void assertJson(String json, QueryValue value) {
        assertEquals(json, GoJson.encodeString(new ResultJson(value)));
    }

    @Test
    void timesAreSecondsAndValuesStrings() {
        assertJson("[1772359200,\"0.1\"]", new QueryValue.Scalar(1772359200000L, 0.1));
        assertJson("[1772359200.5,\"NaN\"]", new QueryValue.Scalar(1772359200500L, Double.NaN));
        assertJson("[0.001,\"+Inf\"]", new QueryValue.Scalar(1, Double.POSITIVE_INFINITY));
        assertJson("[0,\"100000000000000000000000\"]", new QueryValue.Scalar(0, 1e23));
    }

    @Test
    void vectors() {
        assertJson("[]", new QueryValue.Vector(List.of()));
        assertJson("[{\"metric\":{\"a\":\"\uFFFD\",\"b.c\":\"\\\"\"},\"value\":[1,\"-0\"]},{\"metric\":{},\"value\":[1,\"2\"]}]",
            new QueryValue.Vector(List.of(new Sample(Labels.of(Map.of("b.c", "\"", "a", "\uDCFF")), 1000, -0.0, null, false),
                new Sample(Labels.EMPTY, 1000, 2, null, false))));
    }
}
