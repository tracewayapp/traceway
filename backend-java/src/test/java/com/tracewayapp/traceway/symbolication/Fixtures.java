package com.tracewayapp.traceway.symbolication;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The files the Go tests read, from the Go tree. */
public final class Fixtures {
    public static final String JS = "services/testdata/sourcemapcache/";
    public static final String DART = "symbolicator/dart/fixtures/";
    public static final String IOS = "symbolicator/ios/fixtures/sample/";
    public static final String ANDROID = "symbolicator/android/fixtures/";

    private Fixtures() {}

    public static byte[] bytes(String path) {
        try {
            return Files.readAllBytes(Path.of("../backend/app", path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String text(String path) {
        return new String(bytes(path), StandardCharsets.UTF_8);
    }

    public static List<String> lines(String text) {
        return text.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
    }
}
