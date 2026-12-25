package com.tracewayapp.traceway.web.frontend;

import com.tracewayapp.traceway.db.ResourceFiles;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrontendFilesTest {
    private final FrontendFiles files = new FrontendFiles();

    @Test
    void readsTheFilesOfTheBundle() {
        assertTrue(files.file("index.html").orElseThrow().length > 0);
        assertTrue(files.file("ai-traces/users.html").isPresent());
    }

    /** {@code ai-traces} is a page and also the directory of the pages below it, so its path must lead to the dashboard. */
    @ParameterizedTest
    @ValueSource(strings = {"", "ai-traces", "ai-traces/", "embed", "missing", "../application.properties", "a//b"})
    void whatIsNoFileHasNoContent(String name) {
        assertEquals(Optional.empty(), files.file(name));
    }

    @Test
    void aDirectoryInAJarIsNoFileEither() {
        String inJar = "org/junit/jupiter/api";
        assertNotNull(ResourceFiles.read(inJar + "/Test.class"));
        assertNull(ResourceFiles.read(inJar));
    }
}
