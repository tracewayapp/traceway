package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.alerting.AlertModels.NotificationRule;
import java.util.UUID;

final class ReleaseRegression {
    private ReleaseRegression() {}

    static EvalResult evaluate(NotificationRule rule, UUID projectId) {
        return EvalResult.NOTHING;
    }
}
