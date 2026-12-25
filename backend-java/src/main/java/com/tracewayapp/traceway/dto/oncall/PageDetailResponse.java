package com.tracewayapp.traceway.dto.oncall;

import com.tracewayapp.traceway.models.oncall.PageNotification;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** An on-call page, whom it was sent to, and the names of the organization's members by id. */
public record PageDetailResponse(List<Delivery> notifications, OncallPageResponse page, Map<String, String> users) {
    /** One message of the page to one person or channel. */
    public record Delivery(int id, int pageId, int level, int iteration, @Nullable Integer userId, String targetDesc,
            String methodType, String status, String errorMsg, @Nullable Instant scheduledFor, Instant createdAt,
            @Nullable Instant sentAt) {

        public static Delivery of(PageNotification notification) {
            return new Delivery(notification.id(), notification.pageId(), notification.level(), notification.iteration(),
                    notification.userId(), notification.targetDesc(), notification.methodType(), notification.status(),
                    notification.errorMsg(), notification.scheduledFor(), notification.createdAt(), notification.sentAt());
        }
    }
}
