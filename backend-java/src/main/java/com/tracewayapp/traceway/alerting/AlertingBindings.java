package com.tracewayapp.traceway.alerting;

import com.tracewayapp.traceway.outbox.OutboxRepository;
import com.tracewayapp.traceway.outbox.SqlOutboxRepository;
import dagger.Binds;

/** The repositories of alerting in the main database. */
@dagger.Module
public abstract class AlertingBindings {
    private AlertingBindings() {}

    @Binds
    abstract OutboxRepository outboxRepository(SqlOutboxRepository implementation);

    @Binds
    abstract NotificationChannelRepository notificationChannelRepository(SqlNotificationChannelRepository implementation);

    @Binds
    abstract NotificationRuleRepository notificationRuleRepository(SqlNotificationRuleRepository implementation);

    @Binds
    abstract NotificationRuleFiringRepository notificationRuleFiringRepository(SqlNotificationRuleFiringRepository implementation);

    @Binds
    abstract NotificationRuleStateRepository notificationRuleStateRepository(SqlNotificationRuleStateRepository implementation);
}
