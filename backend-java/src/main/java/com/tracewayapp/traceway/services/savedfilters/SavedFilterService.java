package com.tracewayapp.traceway.services.savedfilters;

import com.tracewayapp.traceway.dto.savedfilters.SavedFilterCreateRequest;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterUpdateRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.metrics.SavedFilter;
import com.tracewayapp.traceway.models.metrics.SavedFilterWithCreator;
import com.tracewayapp.traceway.repositories.transactional.ProjectRepository;
import com.tracewayapp.traceway.repositories.transactional.SavedFilterRepository;
import com.tracewayapp.traceway.services.accounts.OrganizationRoles;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.TextFormat;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The saved filters of the dashboard pages: each user has their own, and the members of a project share some. */
@Service
public class SavedFilterService {
    private static final String UNKNOWN_PAGE = "Unsupported saved filter page";
    /** Of the shared ones, and of the personal ones of a user. */
    private static final int MAX_PER_PAGE = 100;
    /** In characters. */
    private static final int MAX_NAME_LENGTH = 100;

    private final SavedFilterRepository savedFilterRepository;
    private final ProjectRepository projectRepository;

    SavedFilterService(SavedFilterRepository savedFilterRepository, ProjectRepository projectRepository) {
        this.savedFilterRepository = savedFilterRepository;
        this.projectRepository = projectRepository;
    }

    /** The shared ones and the user's own. */
    public List<SavedFilterWithCreator> list(UUID projectId, int userId, String page) {
        if (!SavedQuery.isPage(page)) {
            throw ApiException.badRequest(UNKNOWN_PAGE);
        }
        return savedFilterRepository.list(projectId, page, userId);
    }

    @Transactional
    public SavedFilter create(UUID projectId, int userId, SavedFilterCreateRequest request) {
        String page = request.page();
        if (!SavedQuery.isPage(page)) {
            throw ApiException.invalid(UNKNOWN_PAGE);
        }
        Integer ownerId = isPersonal(request.visibility()) ? userId : null;
        if (ownerId == null) {
            requireSharedWrite(projectId, userId);
        }
        Instant now = now();
        SavedFilter filter = new SavedFilter(0, projectId, ownerId, page, validName(request.name()),
                SavedQuery.canonical(page, request.query()), userId, now, now);
        List<SavedFilterWithCreator> existing = group(filter, userId);
        if (existing.size() >= MAX_PER_PAGE) {
            throw ApiException.invalid("A page can have at most 100 filters in this group");
        }
        requireFreeName(existing, filter.name(), 0);
        return filter.withId(savedFilterRepository.create(filter));
    }

    @Transactional
    public SavedFilter update(UUID projectId, int userId, int id, SavedFilterUpdateRequest request) {
        SavedFilter filter = findWritable(projectId, userId, id);
        if (request.visibility() != null) {
            throw ApiException.invalid("Save a new filter to change visibility");
        }
        String name = filter.name();
        if (request.name() != null) {
            name = validName(request.name());
            requireFreeName(group(filter, userId), name, id);
        }
        String query = request.query() == null ? filter.query() : SavedQuery.canonical(filter.page(), request.query());
        SavedFilter edited = filter.edited(name, query, now());
        savedFilterRepository.update(edited);
        return edited;
    }

    @Transactional
    public void delete(UUID projectId, int userId, int id) {
        findWritable(projectId, userId, id);
        savedFilterRepository.delete(projectId, id);
    }

    private static boolean isPersonal(String visibility) {
        return switch (visibility) {
            case "personal" -> true;
            case "", "shared" -> false;
            default -> throw ApiException.invalid("Visibility must be personal or shared");
        };
    }

    /** A personal filter is only found for its owner, who may always change it. */
    private SavedFilter findWritable(UUID projectId, int userId, int id) {
        SavedFilter filter = savedFilterRepository.find(projectId, id, userId)
                .orElseThrow(() -> ApiException.notFound("Saved filter not found"));
        if (filter.isShared()) {
            requireSharedWrite(projectId, userId);
        }
        return filter;
    }

    private void requireSharedWrite(UUID projectId, int userId) {
        String role = projectRepository.getEffectiveRole(projectId, userId);
        if (role.isEmpty() || role.equals(OrganizationRoles.READ_ONLY)) {
            throw ApiException.forbidden("Project write access is required for shared filters");
        }
    }

    /** The filters whose names the filter's own must differ from: the shared ones, or those of its owner. */
    private List<SavedFilterWithCreator> group(SavedFilter filter, int userId) {
        return savedFilterRepository.list(filter.projectId(), filter.page(), userId).stream()
                .filter(other -> (other.ownerId() == null) == filter.isShared()).toList();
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
