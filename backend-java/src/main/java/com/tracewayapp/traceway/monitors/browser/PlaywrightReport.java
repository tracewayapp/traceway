package com.tracewayapp.traceway.monitors.browser;

import com.tracewayapp.traceway.json.GoJson;

import java.io.IOException;
import java.util.List;

/** What Playwright's JSON reporter writes, reduced to what a monitor needs. */
record PlaywrightReport(List<Suite> suites, List<Failure> errors, Stats stats) {
    record Stats(double duration) {}

    record Suite(List<Suite> suites, List<Spec> specs) {}

    record Spec(String title, boolean ok, List<Test> tests) {}

    record Test(List<TestResult> results) {}

    record TestResult(String status, Failure error, List<Failure> errors, List<Attachment> attachments) {}

    record Failure(String message) {}

    record Attachment(String contentType, String path) {}

    /** {@code error} and {@code screenshot} (a file) are empty when there is none. */
    record Summary(boolean passed, double durationMs, String error, String screenshot) {}

    static Summary read(byte[] json) throws IOException {
        PlaywrightReport report = GoJson.decode(json, PlaywrightReport.class);
        double duration = report.stats == null ? 0 : report.stats.duration;
        Reading reading = new Reading();
        orEmpty(report.suites).forEach(reading::suite);
        if (reading.specs == 0) {
            List<Failure> errors = orEmpty(report.errors);
            return new Summary(false, duration, errors.isEmpty() ? "the script contains no tests"
                    : Commands.withoutAnsi(text(errors.getFirst().message)), "");
        }
        return new Summary(reading.passed, duration, reading.error, reading.screenshot);
    }

    /** Keeps the first failure and the first screenshot while walking the suites. */
    private static final class Reading {
        private int specs;
        private boolean passed = true;
        private String error = "";
        private String screenshot = "";

        private void suite(Suite suite) {
            for (Spec spec : orEmpty(suite.specs)) {
                specs++;
                passed &= spec.ok;
                for (Test test : orEmpty(spec.tests)) {
                    orEmpty(test.results).forEach(result -> result(spec, result));
                }
            }
            orEmpty(suite.suites).forEach(this::suite);
        }

        private void result(Spec spec, TestResult result) {
            String status = text(result.status);
            if (status.equals("passed") || status.equals("skipped")) {
                return;
            }
            if (error.isEmpty()) {
                error = text(spec.title) + ": " + Commands.withoutAnsi(message(result, status));
            }
            if (screenshot.isEmpty()) {
                screenshot = orEmpty(result.attachments).stream()
                        .filter(a -> "image/png".equals(a.contentType) && !text(a.path).isEmpty())
                        .map(Attachment::path).findFirst().orElse("");
            }
        }

        private static String message(TestResult result, String status) {
            if (result.error != null && !text(result.error.message).isEmpty()) {
                return result.error.message;
            }
            return orEmpty(result.errors).stream().map(e -> text(e.message)).filter(m -> !m.isEmpty())
                    .findFirst().orElse("test " + status);
        }
    }

    private static String text(String s) {
        return s == null ? "" : s;
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }
}
