package com.tracewayapp.traceway.symbolication.service;

import com.tracewayapp.traceway.symbolication.android.R8Artifact;
import com.tracewayapp.traceway.symbolication.dart.DartSymbols;
import com.tracewayapp.traceway.symbolication.ios.IosSymbols;
import com.tracewayapp.traceway.symbolication.sourcemap.SourceMapArtifact;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.Predicate;

/** What an artifact is built from. */
enum ArtifactKind {
    SOURCE_MAP(SourceMapArtifact::isValid, "failed to read tw artifact, rebuilding from source map",
            "failed to refresh tw artifact in storage"),
    DART(DartSymbols::isValid, "failed to read dart flat artifact, rebuilding", "failed to persist dart flat artifact"),
            IOS(IosSymbols::isValid, "failed to read ios flat artifact, rebuilding", "failed to persist ios flat artifact"),
            ANDROID(R8Artifact::isValid, "failed to read android mapping artifact, rebuilding",
            "failed to persist android mapping artifact");

    private final Predicate<ByteBuffer> valid;
    final String readFailure;
    final String writeFailure;

    ArtifactKind(Predicate<ByteBuffer> valid, String readFailure, String writeFailure) {
        this.valid = valid;
        this.readFailure = readFailure;
        this.writeFailure = writeFailure;
    }

    boolean isValid(ByteBuffer artifact) {
        return valid.test(artifact);
    }

    /** Whether the bytes are an artifact of any kind. */
    static boolean isAny(ByteBuffer artifact) {
        return Arrays.stream(values()).anyMatch(kind -> kind.isValid(artifact));
    }
}
