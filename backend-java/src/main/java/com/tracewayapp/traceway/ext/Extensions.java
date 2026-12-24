package com.tracewayapp.traceway.ext;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.alerting.AlertHooks;
import com.tracewayapp.traceway.app.Additions;
import com.tracewayapp.traceway.app.App;
import com.tracewayapp.traceway.app.ExtensionPoints;
import com.tracewayapp.traceway.app.Module;
import com.tracewayapp.traceway.db.ClickHouse;
import com.tracewayapp.traceway.db.Migrations;
import com.tracewayapp.traceway.db.PostgresMigrations;
import com.tracewayapp.traceway.http.Router;
import com.tracewayapp.traceway.ingest.IngestPermission;
import com.tracewayapp.traceway.ingest.IngestSlots;
import com.tracewayapp.traceway.ingest.ReportEvent;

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
 * <p>Handlers use the server's own middleware, which {@link #routes} hands over: {@code server.auth()::authenticate} for a
 * signed-in user, {@code server.access()} for roles and {@code server.transactional()} for a transaction around the request.
 */
public final class Extensions implements Additions {
    private final List<Consumer<ExtensionPoints>> hooks = new ArrayList<>();
    private final List<Routes> routes = new ArrayList<>();
    private final List<Startup> startups = new ArrayList<>();
    private IngestSlots slots = IngestSlots.DEFAULT;

    /** Work after the databases are migrated and before the server's own workers start; a failure stops the server. */
    @FunctionalInterface
    public interface Startup {
        void run(ExtensionPoints server) throws Exception;
    }

    /** Registers handlers under {@code /api}. */
    @FunctionalInterface
    public interface Routes {
        void register(Router.Group api, ExtensionPoints server);
    }

    Extensions() {}

    static Extensions of(List<Extension> extensions) {
        Extensions all = new Extensions();
        extensions.forEach(extension -> extension.extend(all));
        return all;
    }

    private Extensions hook(Consumer<ExtensionPoints> hook) {
        hooks.add(hook);
        return this;
    }

    /** Adds routes under {@code /api}. They come after the server's own. */
    public Extensions routes(Routes register) {
        routes.add(register);
        return this;
    }

    /** Decides per organization what uploads may still store. It is asked for every upload and must answer from memory. */
    public Extensions ingestPermission(IntFunction<IngestPermission> byOrganization) {
        return hook(server -> server.ingestPermissions().decidedBy(byOrganization));
    }

    public Extensions projectLimit(Limit limit) {
        return hook(server -> server.projects().setLimit(limit::check));
    }

    /** Pending invitations count as members only when the limit counts them. */
    public Extensions memberLimit(Limit limit) {
        return hook(server -> server.accounts().memberLimit = limit::check);
    }

    public Extensions monitorLimit(Limit limit) {
        return hook(server -> server.checks().set(limit::check));
    }

    /** Limits how many organizations a user creates. A server that is not a cloud server allows only one in all. */
    public Extensions organizationLimit(Limit limit) {
        return hook(server -> server.accounts().organizationLimit = limit::check);
    }

    /** Hears of every stored upload, on the request that brought it. */
    public Extensions onReport(Consumer<ReportEvent> hook) {
        return hook(server -> server.reports().register(hook));
    }

    /** Hears of every firing alert, in its transaction. A hook that fails loses its own rows and never the alert. */
    public Extensions onAlert(AlertHooks.Hook hook) {
        return hook(server -> server.alerts().register(hook));
    }

    /** Runs when an organization and its owner were created, also by the bootstrap file. A failure undoes the registration. */
    public Extensions afterRegistration(AccountHooks.PostRegistration hook) {
        return hook(server -> server.accounts().postRegistration.add(hook));
    }

    /** The same with the request, for its cookies and headers; there is none when the bootstrap file creates the organization. */
    public Extensions afterRegistrationRequest(AccountHooks.PostRegistrationRequest hook) {
        return hook(server -> server.accounts().postRegistrationRequest.add(hook));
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
        return hook(server -> server.email().registerTemplate(name, source));
    }

    public Extensions afterStartup(Startup hook) {
        startups.add(hook);
        return this;
    }

    /** Runs when the server shuts down, after the last upload was reported, with the time that is left. */
    public Extensions onShutdown(Consumer<Duration> hook) {
        return hook(server -> server.reports().afterLastReport(hook));
    }

    /** How many uploads per CPU are processed at once, 4 by default; {@code INGEST_MAX_CONCURRENT} wins. More need more memory. */
    public Extensions ingestSlotsPerCpu(int slots) {
        this.slots = new IngestSlots(slots);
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

    @Override
    public IngestSlots ingestSlots() {
        return slots;
    }

    @Override
    public Module attachTo(ExtensionPoints server) {
        hooks.forEach(hook -> hook.accept(server));
        return new Module() {
            @Override
            public String name() {
                return "extensions";
            }

            @Override
            public void routes(App app, Router.Group api, Router.Group root) {
                routes.forEach(register -> register.register(api, server));
            }

            @Override
            public void start(App app) throws Exception {
                for (Startup startup : startups) {
                    startup.run(server);
                }
            }
        };
    }
}
