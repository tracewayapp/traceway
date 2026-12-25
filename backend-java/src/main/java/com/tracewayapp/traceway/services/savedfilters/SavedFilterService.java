package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.dto.savedfilters.SavedFilterCreateRequest;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterUpdateRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.metrics.SavedFilter;
import com.tracewayapp.traceway.models.metrics.SavedFilterWithCreator;
import com.tracewayapp.traceway.repositories.transactional.SavedFilterRepository;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The saved filters of the logs and spans pages, which the members of a project share. */
@Service
public class SavedFilterService {
    private static final String UNKNOWN_PAGE = "page must be logs or spans";
    private static final int MAX_PER_PAGE = 100;
    /** In characters. */
    private static final int MAX_NAME_LENGTH = 100;

    private final SavedFilterRepository savedFilterRepository;

    SavedFilterService(SavedFilterRepository savedFilterRepository) {
        this.savedFilterRepository = savedFilterRepository;
    }

    public List<SavedFilterWithCreator> list(UUID projectId, String page) {
        if (!SavedQuery.isPage(page)) {
            throw ApiException.badRequest(UNKNOWN_PAGE);
        }
        return savedFilterRepository.list(projectId, page);
    }

    @Transactional
    public SavedFilter create(UUID projectId, int userId, SavedFilterCreateRequest request) {
        String page = request.page();
        if (!SavedQuery.isPage(page)) {
            throw ApiException.invalid(UNKNOWN_PAGE);
        }
        String name = validName(request.name());
        String query = SavedQuery.canonical(page, request.query());
        List<SavedFilterWithCreator> existing = savedFilterRepository.list(projectId, page);
        if (existing.size() >= MAX_PER_PAGE) {
            throw ApiException.invalid("A project can have at most 100 saved filters per page");
        }
        requireFreeName(existing, name, 0);
        Instant now = now();
        SavedFilter filter = new SavedFilter(0, projectId, page, name, query, userId, now, now);
        return filter.withId(savedFilterRepository.create(filter));
    }

    @Transactional
    public SavedFilter update(UUID projectId, int id, SavedFilterUpdateRequest request) {
        SavedFilter filter = find(projectId, id);
        String name = filter.name();
        if (request.name() != null) {
            name = validName(request.name());
            requireFreeName(savedFilterRepository.list(projectId, filter.page()), name, id);
        }
        String query = request.query() == null ? filter.query() : SavedQuery.canonical(filter.page(), request.query());
        SavedFilter edited = filter.edited(name, query, now());
        savedFilterRepository.update(edited);
        return edited;
    }

    @Transactional
    public void delete(UUID projectId, int id) {
        find(projectId, id);
        savedFilterRepository.delete(projectId, id);
    }

    private SavedFilter find(UUID projectId, int id) {
        return savedFilterRepository.find(projectId, id).orElseThrow(() -> ApiException.notFound("Saved filter not found"));
    }

    /** As precise as PostgreSQL keeps it, so that an answer and a later read agree. */
    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private static String validName(String typed) {
        String name = Strings.trimSpace(typed);
        if (name.isEmpty()) {
            throw ApiException.invalid("Name is required");
        }
        if (TextFormat.runeCount(name) > MAX_NAME_LENGTH) {
            throw ApiException.invalid("Name must be at most 100 characters");
        }
        return name;
    }

    /** Ignoring case, so that "Slow requests" and "slow requests" cannot both appear in the menu. */
    private static void requireFreeName(List<SavedFilterWithCreator> existing, String name, int exceptId) {
        if (existing.stream().anyMatch(filter -> filter.id() != exceptId && filter.name().equalsIgnoreCase(name))) {
            throw ApiException.invalid("A saved filter with this name already exists");
        }
    }
}
