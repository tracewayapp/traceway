package com.tracewayapp.traceway.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class UuidsTest {
    @Test
    void idsForRowsAreRandomOnesAndDiffer() {
        Supplier<UUID> first = Uuids.forRows();
        Supplier<UUID> second = Uuids.forRows();
        List<UUID> ids = Stream.concat(Stream.generate(first).limit(1000), Stream.generate(second).limit(1000)).toList();
        assertEquals(2000, ids.stream().distinct().count());
        assertEquals(List.of(4), ids.stream().map(UUID::version).distinct().toList());
        assertEquals(List.of(2), ids.stream().map(UUID::variant).distinct().toList());
    }
}
