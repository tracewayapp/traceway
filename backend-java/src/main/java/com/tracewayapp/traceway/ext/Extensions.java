package com.tracewayapp.traceway.ext;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.alerting.AlertHooks;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.db.Migrations;
import com.tracewayapp.traceway.db.PostgresMigrations;
import com.tracewayapp.traceway.email.EmailService;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.IngestMiddleware;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.ReportEvent;
import com.tracewayapp.traceway.ingest.ReportHooks;
import com.tracewayapp.traceway.monitors.CheckLimit;
import com.tracewayapp.traceway.projects.ProjectHooks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SortedMap;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Everything an {@link Extension} can add to the server. Hooks that get a transaction write in it, so their rows appear
 * together with what they belong to, or not at all.
 *
 * <p>Handlers use the server's own middleware: {@code AppAuth.USE_APP_AUTH} for a signed-in user, {@code Access} for roles and
 * {@code Transactional.TRANSACTIONAL} for a transaction around the request.
 */
public final class Extensions {
    private final List<Consumer<Router.Group>> routes = new ArrayList<>();
    private final List<Startup> startups = new ArrayList<>();

    /** Work after the databases are migrated and before the server's own workers start; a failure stops the server. */
    @FunctionalInterface
    public interface Startup {
        void run(App app) throws Exception;
    }

    Extensions() {}

    /** Adds routes under {@code /api}. They come after the server's own. */
    public Extensions routes(Consumer<Router.Group> register) {
        routes.add(register);
        return this;
    }

    /** Decides per organization what uploads may still store. It is asked for every upload and must answer from memory. */
    public Extensions ingestPermission(IntFunction<IngestPermission> byOrganization) {
        IngestPermission.register(byOrganization);
        return this;
    }

    public Extensions projectLimit(Limit limit) {
        ProjectHooks.setLimit(limit::check);
        return this;
    }

    /** Pending invitations count as members only when the limit counts them. */
    public Extensions memberLimit(Limit limit) {
        AccountHooks.memberLimit = limit::check;
        return this;
    }

    public Extensions monitorLimit(Limit limit) {
        CheckLimit.Hook.install(limit::check);
        return this;
    }

    /** Limits how many organizations a user creates. A server that is not a cloud server allows only one in all. */
    public Extensions organizationLimit(Limit limit) {
        AccountHooks.organizationLimit = limit::check;
        return this;
    }

    /** Hears of every stored upload, on the request that brought it. */
    public Extensions onReport(Consumer<ReportEvent> hook) {
        ReportHooks.register(hook);
        return this;
    }

    /** Hears of every firing alert, in its transaction. A hook that fails loses its own rows and never the alert. */
    public Extensions onAlert(AlertHooks.Hook hook) {
        AlertHooks.register(hook);
        return this;
    }

    /** Runs when an organization and its owner were created, also by the bootstrap file. A failure undoes the registration. */
    public Extensions afterRegistration(AccountHooks.PostRegistration hook) {
        AccountHooks.POST_REGISTRATION.add(hook);
        return this;
    }

    /** The same with the request, for its cookies and headers; there is none when the bootstrap file creates the organization. */
    public Extensions afterRegistrationRequest(AccountHooks.PostRegistrationRequest hook) {
        AccountHooks.POST_REGISTRATION_REQUEST.add(hook);
        return this;
    }

    /**
     * Adds tables to a PostgreSQL main database, after the server's own migrations. Every extension needs a ledger of its own.
     *
     * @param statements SQL by a name such as {@code 000001_create_notes}; the number is the version
     * @param atomic     see {@link PostgresMigrations}
     */
    public Extensions postgresMigrations(String table, SortedMap<String, String> statements, boolean atomic) {
        Migrations.addPostgres(PostgresMigrations.of(table, statements, atomic));
        return this;
    }

    /** Adds an email template, or replaces the server's template of that name. */
    public Extensions emailTemplate(String name, String source) {
        EmailService.registerTemplate(name, source);
        return this;
    }

    public Extensions afterStartup(Startup hook) {
        startups.add(hook);
        return this;
    }

    /** Runs when the server shuts down, after the last upload was reported, with the time that is left. */
    public Extensions onShutdown(Consumer<Duration> hook) {
        ReportHooks.afterLastReport(hook);
        return this;
    }

    /** How many uploads per CPU are processed at once, 4 by default; {@code INGEST_MAX_CONCURRENT} wins. More need more memory. */
    public Extensions ingestSlotsPerCpu(int slots) {
        IngestMiddleware.slotsPerCpu(slots);
        return this;
    }

    /**
     * Lets ClickHouse collect small inserts, unless {@code CH_ASYNC_INSERT} says otherwise.
     *
     * @param connections how many inserts may wait for ClickHouse at once; never fewer than the server allows itself
     */
    public Extensions asyncInserts(int connections) {
        ClickHouse.useAsyncInserts(connections);
        return this;
    }

    Module module() {
        return new Module() {
            @Override
            public String name() {
                return "extensions";
            }

            @Override
            public void routes(App app, Router.Group api, Router.Group root) {
                routes.forEach(register -> register.accept(api));
            }

            @Override
            public void start(App app) throws Exception {
                for (Startup startup : startups) {
                    startup.run(app);
                }
            }
        };
    }
}
