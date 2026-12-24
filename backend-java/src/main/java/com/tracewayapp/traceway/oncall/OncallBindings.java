package com.tracewayapp.traceway.oncall;

import dagger.Binds;

/** The repositories of oncall in the main database. */
@dagger.Module
public abstract class OncallBindings {
    private OncallBindings() {}

    @Binds
    abstract TeamRepository teamRepository(SqlTeamRepository implementation);

    @Binds
    abstract ScheduleRepository scheduleRepository(SqlScheduleRepository implementation);

    @Binds
    abstract EscalationPolicyRepository escalationPolicyRepository(SqlEscalationPolicyRepository implementation);

    @Binds
    abstract PageRepository pageRepository(SqlPageRepository implementation);

    @Binds
    abstract PageNotificationRepository pageNotificationRepository(SqlPageNotificationRepository implementation);

    @Binds
    abstract ContactMethodRepository contactMethodRepository(SqlContactMethodRepository implementation);
}
