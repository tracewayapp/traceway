package com.tracewayapp.traceway.services.dashboards;

import com.tracewayapp.traceway.error.ApiException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A new order for things a person arranges by hand. */
final class IdOrder {
    static final String STALE_WIDGETS = "The widget list is out of date. Please refresh and try again.";

    private IdOrder() {}

    /** Refuses an order that does not name every id exactly once: somebody else added or removed one meanwhile. */
    static <T> void requireComplete(List<T> order, Set<T> current, String problem) {
        if (order.size() != current.size() || !new HashSet<>(order).equals(current)) {
            throw ApiException.invalid(problem);
        }
    }
}
