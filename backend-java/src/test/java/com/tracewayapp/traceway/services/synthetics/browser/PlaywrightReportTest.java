package com.tracewayapp.traceway.services.synthetics.browser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PlaywrightReportTest {
    private static PlaywrightReport.Summary read(String json) throws IOException {
        return PlaywrightReport.read(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void aPassedReport() throws IOException {
        assertEquals(new PlaywrightReport.Summary(true, 950, "", ""), read("""
                {"suites": [{"specs": [{"title": "page loads", "ok": true,
                  "tests": [{"results": [{"status": "passed", "duration": 812}]}]}]}],
                 "stats": {"duration": 950, "expected": 1, "unexpected": 0}}"""));
    }

    @Test
    void theFirstFailureAndItsScreenshot() throws IOException {
        assertEquals(new PlaywrightReport.Summary(false, 3200, "login works: expect(locator).toContainText failed", "/tmp/x/test-failed-1.png"),
                read("""
                        {"suites": [{"suites": [{"specs": [{"title": "login works", "ok": false, "tests": [{"results": [{
                          "status": "failed", "duration": 3000,
                          "error": {"message": "\\u001b[31mexpect(locator).toContainText\\u001b[0m failed"},
                          "attachments": [
                            {"name": "trace", "contentType": "application/zip", "path": "/tmp/x/trace.zip"},
                            {"name": "screenshot", "contentType": "image/png", "path": "/tmp/x/test-failed-1.png"}]}]}]}]}]}],
                         "stats": {"duration": 3200}}"""));
    }

    @Test
    void aScriptWithoutTestsFails() throws IOException {
        assertEquals(new PlaywrightReport.Summary(false, 12, "SyntaxError: unexpected token", ""),
                read("{\"suites\": [], \"errors\": [{\"message\": \"SyntaxError: unexpected token\"}], \"stats\": {\"duration\": 12}}"));
        assertEquals("the script contains no tests", read("{}").error());
    }

    @Test
    void anEmptyHarnessIsRefused(@TempDir Path dir) {
        assertThrows(BrowserException.class, () -> Playwright.validate(dir));
    }
}
