package com.tracewayapp.traceway.telemetry.read;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.telemetry.model.LogRecord;
import java.util.List;

/** The reads over log_records. */
public interface LogReads extends ChartReads<LogSearch.Charted> {
    static LogReads get() {
        return Repositories.get(LogReads.class);
    }

    /** Sorted by timestamp, severity_number or service_name. */
    Page<LogRecord> search(LogSearch search, Page.Request page, SortOrder order);

    List<LogHistogram.Counted> histogram(LogSearch search, long stepSeconds);

    /** What a browser session logged, oldest first: console lines, navigation, clicks and custom events. */
    List<LogRecord> ofSession(Breadcrumbs query);

    /** @throws VisitorPaths.TooMuchDataException when the range holds more than one read may load */
    VisitorPaths visitorPaths(VisitorPaths.Query query);
}
