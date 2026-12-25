package com.tracewayapp.traceway.services.symbolication;

import com.tracewayapp.traceway.models.projects.Project;
import com.tracewayapp.traceway.services.ingest.hash.ExceptionHash;
import com.tracewayapp.traceway.services.symbolication.upload.SymbolKeys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An issue keeps its hash when its functions get other names, or none: a server with another parser, or an index that an older
 * server wrote, would split it in two.
 */
class FunctionNamesHashTest {
    private static final String BUNDLE = "class Cart{total(n){return n.items.length}}";
    private static final byte[] MAP = bytes("{\"version\":3,\"sources\":[\"src/cart.ts\"],\"names\":[\"Cart\",\"total\"],"
            + "\"mappings\":\"AAAA,MAAMA,KAEJC,SACE\"}");
    /** The index of the bundle with the names that the parser before the scan found. */
    private static final byte[] FORMER_INDEX = Base64.getDecoder().decode(
            "VFdTTQEAAAAEAAAAAQAAAAIAAAAAAAAAAAAAAAAAAAABAAAAAQAAAAAAAAAAAAAAAAAAAAYAAAABAAAABwAAAAAAAAAAAAAAAAAAAAsAAAADAAAA"
                    + "AwAAAAAAAAABAAAAAAAAABQAAAAEAAAABQAAAAAAAAABAAAAAAAAAAsAAABzcmMvY2FydC50cwAAAAAEAAAACQAAAENhcnR0b3RhbA==");
    private static final String TRACE = "TypeError: n is undefined\nanonymous()\n    cart.js:1:12\nanonymous()\n    cart.js:1:21";

    private final MemoryObjects objects = new MemoryObjects();
    private final Project project = new Project(UUID.randomUUID(), "p", "t", "react", 1, Instant.now(), "s", false,
            List.of(), List.of(), List.of(), List.of());

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private String key(String name) {
        return SymbolKeys.sourceMap(project.id(), name);
    }

    private String resolve(Map<String, byte[]> files) {
        objects.data.clear();
        files.forEach((name, data) -> objects.data.put(key(name), data));
        return UploadedSymbols.cachedInMemory(100, 64 << 20, () -> objects).resolveJs(project, TRACE, null);
    }

    @Test
    void namesDoNotEnterTheHash() {
        String scanned = resolve(Map.of("cart.js.map", MAP, "cart.js", bytes(BUNDLE)));
        assertEquals("TypeError: n is undefined\nCart()\n    src/cart.ts:3:3\ntotal()\n    src/cart.ts:4:5", scanned);
        String former = resolve(Map.of("cart.js.map", MAP, "cart.js", bytes(BUNDLE), "cart.js.tw", FORMER_INDEX));
        assertEquals("TypeError: n is undefined\ntotal()\n    src/cart.ts:3:3\ntotal()\n    src/cart.ts:4:5", former);
        String unnamed = resolve(Map.of("cart.js.map", MAP, "cart.js", bytes(BUNDLE + "}")));
        assertEquals("TypeError: n is undefined\nanonymous()\n    src/cart.ts:3:3\nanonymous()\n    src/cart.ts:4:5", unnamed);

        assertEquals(ExceptionHash.of(scanned, false), ExceptionHash.of(former, false));
        assertEquals(ExceptionHash.of(scanned, false), ExceptionHash.of(unnamed, false));
    }

    @Test
    void anIndexOfTheFormerParserIsReadAndNotWrittenAgain() {
        resolve(Map.of("cart.js.map", MAP, "cart.js", bytes(BUNDLE), "cart.js.tw", FORMER_INDEX));
        assertEquals(1, objects.reads(key("cart.js.tw")));
        assertEquals(1, objects.reads());
        assertArrayEquals(FORMER_INDEX, objects.data.get(key("cart.js.tw")));
    }
}
