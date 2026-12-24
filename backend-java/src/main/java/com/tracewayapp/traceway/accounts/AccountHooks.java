package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.http.Ctx;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Extension points of the account flows ({@code controllers.PostRegistrationHooks}, the limit hooks, the member
 * removal cleanup that the on-call domain owns). Register them in a module's {@code init}.
 */
@Singleton
public final class AccountHooks {
    /** {@code PostRegistrationHooks}: after an organization and its owner exist (register, create, bootstrap). */
    public interface PostRegistration {
        void run(Handle tx, Organization org, User user) throws Exception;
    }

    /** {@code PostRegistrationRequestHooks}: the same, with the request (cookies, headers); not run by bootstrap. */
    public interface PostRegistrationRequest {
        void run(Ctx c, Handle tx, Organization org, User user) throws Exception;
    }

    /** Cleanup when a member leaves an organization ({@code oncall.RemoveUserFromOrgSchedules}, teams). */
    public interface MemberRemoved {
        void run(Handle tx, int organizationId, int userId) throws Exception;
    }

    /** A limit hook: throws {@link com.tracewayapp.traceway.projects.ProjectHooks.LimitExceededException}. */
    public interface Limit {
        void check(Handle tx, int id) throws Exception;
    }

    public final List<PostRegistration> postRegistration = new CopyOnWriteArrayList<>();
    public final List<PostRegistrationRequest> postRegistrationRequest = new CopyOnWriteArrayList<>();
    public final List<MemberRemoved> memberRemoved = new CopyOnWriteArrayList<>();
    /** {@code MemberLimitHook}, keyed by organization. */
    public volatile Limit memberLimit;
    /** {@code OrganizationLimitHook}, keyed by user. */
    public volatile Limit organizationLimit;

    @Inject
    AccountHooks() {
}

    public void runPostRegistration(Ctx c, Handle tx, Organization org, User user) throws Exception {
        for (PostRegistration h : postRegistration) {
            h.run(tx, org, user);
        }
        if (c != null) {
            for (PostRegistrationRequest h : postRegistrationRequest) {
                h.run(c, tx, org, user);
            }
        }
    }

    public void runPostRegistrationWithoutRequest(Handle tx, Organization org, User user) throws Exception {
        runPostRegistration(null, tx, org, user);
    }
}
