package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.ListedLog;
import com.tracewayapp.traceway.models.telemetry.LogRecord;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.VisitorPaths;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.models.telemetry.search.LogSearch;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The reads over log_records. */
public interface LogReads extends ChartReads<LogSearch.Charted> {
    /** Sorted by timestamp, severity_number or service_name. */
    Page<ListedLog> search(LogSearch search, Page.Request page, SortOrder order);

    List<LogHistogram.Counted> histogram(LogSearch search, long stepSeconds);

    /** How many logs each project has that the search finds; a project without any is left out. */
    Map<UUID, Long> countByProject(LogSearch search);

    /** @throws UnknownSuggestionException when logs have no such field or key */
    List<String> suggest(LogSearch search, FilterSuggestion wanted);

    /** What a browser session logged, oldest first: console lines, navigation, clicks and custom events. */
    List<LogRecord> ofSession(Breadcrumbs query);

    /** @throws VisitorPathQuery.TooMuchDataException when the range holds more than one read may load */
    VisitorPaths visitorPaths(VisitorPathQuery query);
}
