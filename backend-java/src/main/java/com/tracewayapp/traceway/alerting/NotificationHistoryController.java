package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import com.tracewayapp.traceway.util.Pagination;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.time.Instant;

/** {@code notification_history.controller.go}. */
@Singleton
final class NotificationHistoryController {
    private final FiredNotificationRepository firedNotificationRepository;

    @Inject
    NotificationHistoryController(FiredNotificationRepository firedNotificationRepository) {
        this.firedNotificationRepository = firedNotificationRepository;
    }

    record Request(Pagination.Body pagination, String search, String fromDate, String toDate) {
        Request {
            pagination = pagination == null ? new Pagination.Body(0, 0) : pagination;
        }
    }

    void list(Ctx c) {
        Request r = Bodies.bind(c, Request.class, "Invalid request body");
        if (r == null) {
            return;
        }
        Instant from;
        Instant to;
        try {
            from = time(r.fromDate);
        } catch (IllegalArgumentException e) {
            c.json(400, GoJson.error("Invalid fromDate format"));
            return;
        }
        try {
            to = time(r.toDate);
        } catch (IllegalArgumentException e) {
            c.json(400, GoJson.error("Invalid toDate format"));
            return;
        }
        long page = r.pagination.page();
        int size = r.pagination.pageSize();
        FiredNotificationRepository.History found = firedNotificationRepository
                .findByProject(AuthContext.projectId(c), Math.clamp(page, 1, Integer.MAX_VALUE), size, r.search, from, to);
        c.json(200, new Pagination.Response<>(found.items(), Pagination.of(page, size, found.total())));
    }

    private static Instant time(String s) {
        return s.isEmpty() ? null : GoJson.parseTime(s).toInstant();
    }
}
