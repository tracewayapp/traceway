package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.http.Ctx;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Extension points of the account flows ({@code controllers.PostRegistrationHooks}, the limit hooks, the member
 * removal cleanup that the on-call domain owns). Register them in a module's {@code init}.
 */
public final class AccountHooks {
    private AccountHooks() {}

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

    public static final List<PostRegistration> POST_REGISTRATION = new CopyOnWriteArrayList<>();
    public static final List<PostRegistrationRequest> POST_REGISTRATION_REQUEST = new CopyOnWriteArrayList<>();
    public static final List<MemberRemoved> MEMBER_REMOVED = new CopyOnWriteArrayList<>();
    /** {@code MemberLimitHook}, keyed by organization. */
    public static volatile Limit memberLimit;
    /** {@code OrganizationLimitHook}, keyed by user. */
    public static volatile Limit organizationLimit;

    public static void runPostRegistration(Ctx c, Handle tx, Organization org, User user) throws Exception {
        for (PostRegistration h : POST_REGISTRATION) {
            h.run(tx, org, user);
        }
        if (c != null) {
            for (PostRegistrationRequest h : POST_REGISTRATION_REQUEST) {
                h.run(c, tx, org, user);
            }
        }
    }

    public static void runPostRegistrationWithoutRequest(Handle tx, Organization org, User user) throws Exception {
        runPostRegistration(null, tx, org, user);
    }
}
