package com.tracewayapp.traceway.services.telemetry;

import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.SuggestionsResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.search.FilterSuggestion;
import com.tracewayapp.traceway.repositories.telemetry.DeadlineExceededException;
import com.tracewayapp.traceway.repositories.telemetry.ReadDeadline;
import com.tracewayapp.traceway.repositories.telemetry.SpanReads;
import com.tracewayapp.traceway.repositories.telemetry.TelemetryReadException;
import com.tracewayapp.traceway.repositories.telemetry.UnknownSuggestionException;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;

/** Answers what the rows of a list can be filtered by, while someone types. */
@Service
public class SuggestionService {
    private static final Duration MAX_RANGE = Duration.ofDays(90);
    /** Someone is typing, so a late answer is of no use. */
    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    private static final int MAX_KEY_BYTES = 512;
    private static final int MAX_FIELD_BYTES = 64;
    private static final int MAX_SEARCH_BYTES = 1024;

    private final SpanReads spanReads;

    SuggestionService(SpanReads spanReads) {
        this.spanReads = spanReads;
    }

    /** @param read finds the suggestions among the rows of the period that the other filters of the list match */
    public SuggestionsResponse suggest(FilterSuggestion wanted, Period period, Supplier<List<String>> read) {
        if (!period.from().isBefore(period.to()) || Duration.between(period.from(), period.to()).compareTo(MAX_RANGE) > 0
                || Strings.utf8Length(wanted.key()) > MAX_KEY_BYTES || Strings.utf8Length(wanted.field()) > MAX_FIELD_BYTES
                || Strings.utf8Length(wanted.search()) > MAX_SEARCH_BYTES) {
            throw ApiException.invalid("Invalid suggestion request or time range (maximum 90 days).");
        }
        try {
            return new SuggestionsResponse(ReadDeadline.within(TIMEOUT, read::get));
        } catch (UnknownSuggestionException | DeadlineExceededException e) {
            throw unavailable();
        } catch (TelemetryReadException e) {
            throw spanReads.isReadLimit(e) ? unavailable() : e;
        }
    }

    private static ApiException unavailable() {
        return ApiException.invalid("Suggestions unavailable for this selection.");
    }
}
