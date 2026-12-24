package com.tracewayapp.traceway.monitors.api;

import com.tracewayapp.traceway.app.StatusDomains;
import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.auth.BearerIdentity;
import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.http.Sniff;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.monitors.model.StatusPage;
import com.tracewayapp.traceway.monitors.store.StatusPageRepository;
import com.tracewayapp.traceway.monitors.store.SyntheticCheckRepository;
import com.tracewayapp.traceway.net.HostPort;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.GoBytes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Status pages: their settings, their logo, the public view, and the custom domains they are served on. */
@Singleton
public final class StatusPageController {
    private static final Pattern SLUG = Pattern.compile("[a-z0-9][a-z0-9-]{1,58}[a-z0-9]");
    private static final String LABEL = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?";
    private static final Pattern DOMAIN = Pattern.compile(LABEL + "(\\." + LABEL + ")+");
    private static final int MAX_CHECKS = 50;
    private static final int MAX_LOGO_BYTES = 1 << 20;
    /** No SVG: it can carry scripts, and anonymous visitors get this file. */
    private static final Set<String> LOGO_TYPES = Set.of("image/png", "image/jpeg");

    private final StatusPageRepository statusPageRepository;
    private final ObjectStore objectStore;
    private final Db db;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final PublicStatusPages publicPages;
    /** The host of {@code APP_BASE_URL}, or empty. */
    private final String dashboardHost;

    @Inject
    public StatusPageController(StatusPageRepository statusPageRepository, ObjectStore objectStore, Db db,
            SyntheticCheckRepository syntheticCheckRepository, PublicStatusPages publicPages, Config config) {
        this.statusPageRepository = statusPageRepository;
        this.objectStore = objectStore;
        this.db = db;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.publicPages = publicPages;
        this.dashboardHost = hostOf(config.publicBaseUrl());
    }

    record StatusPageRequest(String name, String slug, boolean isPublic, List<Integer> checkIds, String description,
                             String customDomain, String expectedUpdatedAt) {
        StatusPageRequest {
            name = name.strip();
            slug = slug.strip().toLowerCase(Locale.ROOT);
            description = description.strip();
            customDomain = customDomain.strip().toLowerCase(Locale.ROOT);
            checkIds = checkIds == null ? List.of() : checkIds.stream().map(id -> id == null ? 0 : id).toList();
        }
    }

    // ---- settings --------------------------------------------------------------------------------------------

    public void list(Ctx c) {
        int organizationId = Requests.organizationId(c);
        c.json(200, Map.of("statusPages", statusPageRepository.listByOrganization(Db.tx(c), organizationId)));
    }

    public void create(Ctx c) {
        int organizationId = Requests.organizationId(c);
        StatusPageRequest request = Requests.body(c, StatusPageRequest.class);
        Handle tx = Db.tx(c);
        validate(tx, organizationId, c.host(), request);
        requireFreeSlug(tx, request.slug());
        requireFreeDomain(tx, request.customDomain(), 0);
        // PostgreSQL keeps microseconds; the answer has to name the revision that is stored.
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        StatusPage page = new StatusPage(0, organizationId, request.slug(), request.name(), request.isPublic(),
                RawJson.of(request.checkIds()), request.description(), "", request.customDomain(), now, now);
        c.json(201, page.withId(statusPageRepository.create(tx, page)));
    }

    public void update(Ctx c) {
        int organizationId = Requests.organizationId(c);
        int id = pageId(c);
        StatusPageRequest request = Requests.body(c, StatusPageRequest.class);
        Handle tx = Db.tx(c);
        StatusPage saved = lock(tx, id, organizationId);
        requireRevision(c, request.expectedUpdatedAt(), saved);
        validate(tx, organizationId, c.host(), request);
        if (!request.slug().equals(saved.slug())) {
            requireFreeSlug(tx, request.slug());
        }
        if (!request.customDomain().equals(saved.customDomain())) {
            requireFreeDomain(tx, request.customDomain(), id);
        }
        StatusPage page = new StatusPage(id, organizationId, request.slug(), request.name(), request.isPublic(),
                RawJson.of(request.checkIds()), request.description(), saved.logoKey(), request.customDomain(), saved.createdAt(),
                revisionAfter(saved.updatedAt()));
        statusPageRepository.update(tx, page);
        Db.onCommit(c, () -> {
            publicPages.refresh(saved.slug());
            publicPages.refresh(page.slug());
        });
        c.json(200, page);
    }

    public void delete(Ctx c) {
        int organizationId = Requests.organizationId(c);
        int id = pageId(c);
        Handle tx = Db.tx(c);
        StatusPage page = lock(tx, id, organizationId);
        statusPageRepository.delete(tx, id, organizationId);
        Db.onCommit(c, () -> publicPages.refresh(page.slug()));
        c.json(200, Map.of("deleted", true));
    }

    public void uploadLogo(Ctx c) throws IOException {
        int organizationId = Requests.organizationId(c);
        int id = pageId(c);
        Handle tx = Db.tx(c);
        StatusPage saved = lock(tx, id, organizationId);
        byte[] logo = readLogo(c);
        if (!LOGO_TYPES.contains(Sniff.contentType(logo))) {
            throw HttpException.invalid("The logo must be a PNG or JPEG image.");
        }
        String key = "statuspages/" + id + "/logo";
        objectStore.write(key, logo);
        StatusPage page = saved.withLogo(key, revisionAfter(saved.updatedAt()));
        statusPageRepository.update(tx, page);
        Db.onCommit(c, () -> publicPages.refresh(page.slug()));
        c.json(200, page);
    }

    private static byte[] readLogo(Ctx c) {
        c.limitBody(MAX_LOGO_BYTES);
        try {
            return c.body();
        } catch (IOException e) {
            throw HttpException.invalid("The logo must be 1MB or smaller.");
        }
    }

    // ---- public ----------------------------------------------------------------------------------------------

    /** Unknown and private pages answer alike. */
    public void show(Ctx c) {
        String slug = c.param("slug").toLowerCase(Locale.ROOT);
        c.json(200, (SLUG.matcher(slug).matches() ? publicPages.find(slug) : Optional.<PublicStatusPages.View>empty())
                .orElseThrow(StatusPageController::notFound));
    }

    public void showLogo(Ctx c) {
        String slug = c.param("slug").toLowerCase(Locale.ROOT);
        String key = db.transaction(tx -> statusPageRepository.findPublicBySlug(tx, slug)).map(StatusPage::logoKey).orElse("");
        byte[] logo;
        try {
            logo = key.isEmpty() ? null : objectStore.read(key);
        } catch (IOException e) {
            logo = null;
        }
        if (logo == null) {
            throw HttpException.notFound("Not found");
        }
        c.header("Cache-Control", "public, max-age=300");
        c.data(200, Sniff.contentType(logo), logo);
    }

    /** The public page served on a Host header, or null. */
    public StatusDomains.StatusPage forHost(Ctx c, String requestHost) {
        String host = withoutPort(requestHost);
        if (!DOMAIN.matcher(host).matches() || host.equals(dashboardHost)) {
            return null;
        }
        return db.transaction(tx -> statusPageRepository.findPublicByCustomDomain(tx, host))
                .map(page -> new StatusDomains.StatusPage(page.name(), page.slug(), page.description())).orElse(null);
    }

    // ---- rules -----------------------------------------------------------------------------------------------

    private void validate(Handle tx, int organizationId, String requestHost, StatusPageRequest request) {
        if (request.name().isEmpty()) {
            throw HttpException.invalid("Name is required.");
        }
        if (GoBytes.length(request.name()) > 200) {
            throw HttpException.invalid("Name must be 200 characters or fewer.");
        }
        if (!SLUG.matcher(request.slug()).matches()) {
            throw HttpException.invalid("Slug must be 3-60 characters of lowercase letters, digits, and hyphens.");
        }
        if (request.checkIds().isEmpty()) {
            throw HttpException.invalid("Select at least one check.");
        }
        if (request.checkIds().size() > MAX_CHECKS) {
            throw HttpException.invalid("A status page can show at most 50 checks.");
        }
        if (GoBytes.length(request.description()) > 500) {
            throw HttpException.invalid("Description must be 500 characters or fewer.");
        }
        String domain = request.customDomain();
        if (!domain.isEmpty()) {
            if (!DOMAIN.matcher(domain).matches()) {
                throw HttpException.invalid("Custom domain must be a bare hostname like status.example.com (no scheme or path).");
            }
            if (domain.equals(withoutPort(requestHost)) || domain.equals(dashboardHost)) {
                throw HttpException.invalid("Custom domain must not be the host Traceway itself is served on.");
            }
        }
        for (int checkId : request.checkIds()) {
            if (syntheticCheckRepository.findByIdInOrganization(tx, checkId, organizationId).isEmpty()) {
                throw HttpException.invalid("One of the selected checks does not belong to this organization.");
            }
        }
    }

    private void requireFreeSlug(Handle tx, String slug) {
        if (statusPageRepository.findBySlug(tx, slug).isPresent()) {
            throw HttpException.invalid("This slug is already taken.");
        }
    }

    private void requireFreeDomain(Handle tx, String domain, int ownId) {
        if (!domain.isEmpty() && statusPageRepository.findByCustomDomain(tx, domain).filter(page -> page.id() != ownId)
                .isPresent()) {
            throw HttpException.invalid("This custom domain is already used by another status page.");
        }
    }

    /** An agent has to say which revision it read, so that it cannot overwrite what a person changed meanwhile. */
    private static void requireRevision(Ctx c, String expected, StatusPage saved) {
        BearerIdentity identity = AuthContext.identity(c);
        if (expected.isEmpty()) {
            if (identity != null && identity.isAgent()) {
                throw HttpException.invalid("expectedUpdatedAt is required for agent updates. Use updatedAt from the status page list.");
            }
            return;
        }
        Instant read = Requests.time(expected, HttpException.invalid("expectedUpdatedAt must be an RFC3339 timestamp."));
        if (!read.equals(saved.updatedAt())) {
            throw HttpException.conflict("Status page changed since it was read. List status pages again and review the changes before saving.");
        }
    }

    /** Every change gets a later revision, even within one microsecond or after the clock went back. */
    private static Instant revisionAfter(Instant previous) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return now.isAfter(previous) ? now : previous.truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS);
    }

    private static int pageId(Ctx c) {
        return Requests.id(c, "id", "Invalid status page id");
    }

    private StatusPage lock(Handle tx, int id, int organizationId) {
        return statusPageRepository.findByIdForUpdate(tx, id, organizationId).orElseThrow(StatusPageController::notFound);
    }

    private static HttpException notFound() {
        return HttpException.notFound("Status page not found");
    }

    private static String withoutPort(String host) {
        String name = host.strip().toLowerCase(Locale.ROOT);
        HostPort split = HostPort.split(name);
        return split == null ? name : split.host();
    }

    private static String hostOf(String url) {
        try {
            return Url.parse(url).hostname().toLowerCase(Locale.ROOT);
        } catch (Url.ParseException e) {
            return "";
        }
    }
}
