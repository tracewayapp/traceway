package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.Storage;
import com.tracewayapp.traceway.db.Db;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Each storage leaves out the parts of the others, so what works on one can still miss a part on another. */
class WiringTest {
    @ParameterizedTest
    @EnumSource(Storage.class)
    void everyPartFindsWhatItNeeds(Storage storage) {
        assertEquals(List.of(), Parts.of(new Config(storage, _ -> ""), Db.of(storage, null, null, null)).unresolved());
    }

    @ParameterizedTest
    @EnumSource(Storage.class)
    void everyEndpointSaysWhoMayCallIt(Storage storage) {
        assertEquals(List.of(), Parts.of(new Config(storage, _ -> ""), Db.of(storage, null, null, null)).unguarded());
    }
}
