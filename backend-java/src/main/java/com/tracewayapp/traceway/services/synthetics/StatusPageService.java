package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.dto.synthetics.StatusPageRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.repositories.transactional.StatusPageRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.storage.ObjectStore;
import com.tracewayapp.traceway.util.Sniff;
import com.tracewayapp.traceway.util.TimeText;
import com.tracewayapp.traceway.validation.RequestValidator;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The settings of an organization's status pages; {@link PublicStatusPages} shows them to visitors. */
@Service
public class StatusPageService {
    private static final int MAX_LOGO_BYTES = 1 << 20;
    /** No SVG: it can carry scripts, and anonymous visitors get this file. */
    private static final Set<String> LOGO_TYPES = Set.of("image/png", "image/jpeg");

    private final StatusPageRepository statusPageRepository;
    private final SyntheticCheckRepository syntheticCheckRepository;
    private final PublicStatusPages publicStatusPages;
    private final StatusDomains statusDomains;
    private final RequestValidator requestValidator;
    private final ObjectStore objectStore;
    private final Db db;

    StatusPageService(StatusPageRepository statusPageRepository, SyntheticCheckRepository syntheticCheckRepository,
            PublicStatusPages publicStatusPages, StatusDomains statusDomains, RequestValidator requestValidator,
            ObjectStore objectStore, Db db) {
        this.statusPageRepository = statusPageRepository;
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.publicStatusPages = publicStatusPages;
        this.statusDomains = statusDomains;
        this.requestValidator = requestValidator;
        this.objectStore = objectStore;
        this.db = db;
    }

    public List<StatusPage> list(int organizationId) {
        return statusPageRepository.listByOrganization(organizationId);
    }

    /** @param requestHost the host this request was sent to, which cannot become a custom domain */
    @Transactional
    public StatusPage create(int organizationId, String requestHost, StatusPageRequest request) {
        requestValidator.check(request);
        requireUsableDomain(request.customDomain(), requestHost);
        requireOwnChecks(organizationId, request.checkIds());
        requireFreeSlug(request.slug());
        requireFreeDomain(request.customDomain(), 0);
        // PostgreSQL keeps microseconds; the answer has to name the revision that is stored.
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        StatusPage page = new StatusPage(0, organizationId, request.slug(), request.name(), request.isPublic(),
                RawJson.of(request.checkIds()), request.description(), "", request.customDomain(), now, now);
        return page.withId(statusPageRepository.create(page));
    }

    /** @param agent whether the caller is an agent, which has to say which revision it read */
    @Transactional
    public StatusPage update(int organizationId, int id, boolean agent, String requestHost, StatusPageRequest request) {
        StatusPage saved = lock(organizationId, id);
        requireRevision(request.expectedUpdatedAt(), saved, agent);
        requestValidator.check(request);
        requireUsableDomain(request.customDomain(), requestHost);
        requireOwnChecks(organizationId, request.checkIds());
        if (!request.slug().equals(saved.slug())) {
            requireFreeSlug(request.slug());
        }
        if (!request.customDomain().equals(saved.customDomain())) {
            requireFreeDomain(request.customDomain(), id);
        }
        StatusPage page = new StatusPage(id, organizationId, request.slug(), request.name(), request.isPublic(),
                RawJson.of(request.checkIds()), request.description(), saved.logoKey(), request.customDomain(), saved.createdAt(),
                revisionAfter(saved.updatedAt()));
        statusPageRepository.update(page);
        AfterCommit.run(() -> {
            publicStatusPages.refresh(saved.slug());
            publicStatusPages.refresh(page.slug());
        });
        return page;
    }

    @Transactional
    public void delete(int organizationId, int id) {
        StatusPage page = lock(organizationId, id);
        statusPageRepository.delete(id, organizationId);
        AfterCommit.run(() -> publicStatusPages.refresh(page.slug()));
    }

    /** Stores the logo before the transaction, so that neither the upload nor the storage holds the database. */
    public StatusPage changeLogo(int organizationId, int id, InputStream upload) throws IOException {
        if (statusPageRepository.findByIdForOrganization(id, organizationId).isEmpty()) {
            throw notFound();
        }
        byte[] logo = upload.readNBytes(MAX_LOGO_BYTES + 1);
        if (logo.length > MAX_LOGO_BYTES) {
            throw ApiException.invalid("The logo must be 1MB or smaller.");
        }
        if (!LOGO_TYPES.contains(Sniff.contentType(logo))) {
            throw ApiException.invalid("The logo must be a PNG or JPEG image.");
        }
        String key = "statuspages/" + id + "/logo";
        objectStore.write(key, logo);
        return db.transaction(() -> {
            StatusPage saved = lock(organizationId, id);
            StatusPage page = saved.withLogo(key, revisionAfter(saved.updatedAt()));
            statusPageRepository.update(page);
            AfterCommit.run(() -> publicStatusPages.refresh(page.slug()));
            return page;
        });
    }

    /** The logo of a public page, empty when it has none. */
    public Optional<byte[]> publicLogo(String slug) {
        String key = statusPageRepository.findPublicBySlug(slug).map(StatusPage::logoKey).orElse("");
        if (key.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectStore.read(key));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private void requireUsableDomain(String domain, String requestHost) {
        if (domain.isEmpty()) {
            return;
        }
        if (!StatusDomains.isDomain(domain)) {
            throw ApiException.invalid("Custom domain must be a bare hostname like status.example.com (no scheme or path).");
        }
        if (statusDomains.isDashboard(domain, requestHost)) {
            throw ApiException.invalid("Custom domain must not be the host Traceway itself is served on.");
        }
    }

    private void requireOwnChecks(int organizationId, List<Integer> checkIds) {
        for (int checkId : checkIds) {
            if (syntheticCheckRepository.findByIdInOrganization(checkId, organizationId).isEmpty()) {
                throw ApiException.invalid("One of the selected checks does not belong to this organization.");
            }
        }
    }

    private void requireFreeSlug(String slug) {
        if (statusPageRepository.findBySlug(slug).isPresent()) {
            throw ApiException.invalid("This slug is already taken.");
        }
    }

    private void requireFreeDomain(String domain, int ownId) {
        if (!domain.isEmpty() && statusPageRepository.findByCustomDomain(domain).filter(page -> page.id() != ownId).isPresent()) {
            throw ApiException.invalid("This custom domain is already used by another status page.");
        }
    }

    /** An agent must not overwrite what a person changed since it read the page. */
    private static void requireRevision(String expected, StatusPage saved, boolean agent) {
        if (expected.isEmpty()) {
            if (agent) {
                throw ApiException.invalid("expectedUpdatedAt is required for agent updates. "
                        + "Use updatedAt from the status page list.");
            }
            return;
        }
        Instant read = TimeText.read(expected)
                .orElseThrow(() -> ApiException.invalid("expectedUpdatedAt must be an RFC3339 timestamp."));
        if (!read.equals(saved.updatedAt())) {
            throw ApiException.conflict("Status page changed since it was read. "
                    + "List status pages again and review the changes before saving.");
        }
    }

    /** Every change gets a later revision, even within one microsecond or after the clock went back. */
    private static Instant revisionAfter(Instant previous) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        return now.isAfter(previous) ? now : previous.truncatedTo(ChronoUnit.MICROS).plus(1, ChronoUnit.MICROS);
    }

    private StatusPage lock(int organizationId, int id) {
        return statusPageRepository.findByIdForUpdate(id, organizationId).orElseThrow(StatusPageService::notFound);
    }

    private static ApiException notFound() {
        return ApiException.notFound("Status page not found");
    }
}
