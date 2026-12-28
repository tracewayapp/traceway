package com.tracewayapp.traceway.repositories.telemetry.embedded;

import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.util.List;

/**
 * Adds the requests of a time range up per endpoint. One is satisfied within 750 ms and tolerated within 1.5 s, both moved by the
 * endpoint's slow threshold.
 */
interface EndpointGroups {
    /** @param streams whether requests that streamed count */
    List<EndpointGroup> read(Window window, NameFilter filter, boolean streams);
}
