package com.tracewayapp.traceway.symbolicator;

import com.tracewayapp.traceway.symbolicator.dart.DartSymbols;
import com.tracewayapp.traceway.symbolicator.ios.IosSymbols;
import com.tracewayapp.traceway.symbolicator.sourcemap.SourceMapArtifact;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Servers of any language share one bucket, so an index has to be the one the others would have written. They all check this
 * list of the Go tree.
 */
class IndexContractTest {
    private static final Map<String, String> DSYM_BUILDS = Map.of(
            "sample.dsym", "2dd71042118432be8f92dd4e3d3fe24a", "shop.dsym", "4c4c448055553144a101f12b7a1daa02");

    static List<String> indexes() {
        return Fixtures.lines(Fixtures.text("symbolicator/testdata/indexes.sha256"));
    }

    @ParameterizedTest
    @MethodSource("indexes")
    void writesTheIndexTheOthersWrite(String line) throws Exception {
        String[] hashAndPath = line.split("  ", 2);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(index("symbolicator/" + hashAndPath[1]));
        assertEquals(hashAndPath[0], HexFormat.of().formatHex(hash));
    }

    private static byte[] index(String path) throws Exception {
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (path.endsWith(".map")) {
            String bundle = path.substring(0, path.length() - ".map".length());
            boolean uploaded = Files.exists(Path.of("../backend/app", bundle));
            return SourceMapArtifact.build(Fixtures.bytes(path), uploaded ? Fixtures.bytes(bundle) : new byte[0]);
        }
        return path.endsWith(".dsym") ? IosSymbols.build(Fixtures.bytes(path), DSYM_BUILDS.get(name), "")
                : DartSymbols.build(Fixtures.bytes(path));
    }
}
