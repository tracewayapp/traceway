package com.tracewayapp.traceway.services.dashboards.backfill;

import com.tracewayapp.traceway.json.RawJson;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OriginalMetricTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            [{"type":"metric","name":"system.memory.usage","aggregation":"avg"}] | system.memory.usage
            [{"type":"metric","name":"system.memory.usage"}] | system.memory.usage
            [{"type":"metric","name":"system.memory.usage","aggregation":"max"}] |
            [{"type":"metric","name":"system.memory.usage","aggregation":"avg","tagFilters":{"state":"used"}}] |
            [{"type":"metric","name":"a","aggregation":"avg"},{"type":"metric","name":"b","aggregation":"avg"}] |
            [] |
            """)
    void onlyUneditedSourcesNameTheirMetric(String sources, String metric) {
        assertEquals(metric, OtelAgentDashboards.originalMetric(new RawJson(sources)));
    }
}
