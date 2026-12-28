package com.tracewayapp.traceway.web.limits;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IngestSlotsTest {
    @ParameterizedTest
    @CsvSource({"0, 4", "1, 1", "131072, 1", "131073, 2", "393216, 3", "10485760, 4"})
    void aLargerUploadTakesMorePlaces(long bytes, int places) {
        assertEquals(places, IngestSlots.placesOf(bytes));
    }
}
