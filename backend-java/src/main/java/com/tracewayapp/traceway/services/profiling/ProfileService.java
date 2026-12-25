package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.dto.telemetry.FlameGraphResponse;
import com.tracewayapp.traceway.dto.telemetry.ListRequest;
import com.tracewayapp.traceway.dto.telemetry.Period;
import com.tracewayapp.traceway.dto.telemetry.ProfileBreakdownRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileFunctionResponse;
import com.tracewayapp.traceway.dto.telemetry.ProfileRangeRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileSelection;
import com.tracewayapp.traceway.dto.telemetry.ProfileSeriesRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileStacksRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileTopFunctionsRequest;
import com.tracewayapp.traceway.dto.telemetry.ProfileTypesRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.ProfileDimensions;
import com.tracewayapp.traceway.models.telemetry.ProfileGroup;
import com.tracewayapp.traceway.models.telemetry.ProfileSeries;
import com.tracewayapp.traceway.models.telemetry.ProfileType;
import com.tracewayapp.traceway.models.telemetry.TimePoint;
import com.tracewayapp.traceway.models.telemetry.search.ProfileFilter;
import com.tracewayapp.traceway.models.telemetry.search.ProfileRange;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.StackValue;
import com.tracewayapp.traceway.services.profiling.pprof.PprofWriter;
import com.tracewayapp.traceway.services.projects.ProjectCache;
import com.tracewayapp.traceway.util.Strings;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** The profiles the services of a project sent. */
@Service
public class ProfileService {
    private static final int MAX_NAME_LENGTH = 200;
    private static final int MAX_LABEL_KEY_LENGTH = 100;
    /** The types of a service are looked for this far back, so a short range does not empty the picker. */
    private static final Duration TYPES_LOOKBACK = Duration.ofDays(30);
    private static final int USUAL_FUNCTIONS = 25;
    private static final int MAX_FUNCTIONS = 200;

    private final ProfileReads profileReads;
    private final ProjectCache projectCache;

    ProfileService(ProfileReads profileReads, ProjectCache projectCache) {
        this.profileReads = profileReads;
        this.projectCache = projectCache;
    }

    public Page<ProfileGroup> grouped(UUID projectId, ListRequest request) {
        String search = Strings.trimSpace(request.search());
        return profileReads.grouped(request.window(projectId), isLonger(search, MAX_NAME_LENGTH) ? "" : search, request.page(),
                request.order());
    }

    public List<ProfileType> types(UUID projectId, ProfileTypesRequest request) {
        if (request.serviceName().isEmpty()) {
            throw ApiException.badRequest("serviceName is required");
        }
        Instant from = request.period().from();
        Instant to = request.period().to();
        if (!to.equals(Period.UNSET) && to.minus(TYPES_LOOKBACK).isBefore(from)) {
            from = to.minus(TYPES_LOOKBACK);
        }
        return profileReads.types(new Window(projectId, from, to), request.serviceName());
    }

    public ProfileDimensions dimensions(UUID projectId, ProfileRangeRequest request) {
        return profileReads.dimensions(range(projectId, request));
    }

    /** The values of each label the project keeps. */
    public Map<String, List<String>> labels(UUID projectId, ProfileRangeRequest request) {
        return profileReads.labels(range(projectId, request), allowlist(projectId).keys());
    }

    private static ProfileRange range(UUID projectId, ProfileRangeRequest request) {
        requireNamed(request.serviceName(), request.type());
        return new ProfileRange(request.period().window(projectId), request.serviceName(), request.type());
    }

    private static void requireNamed(String serviceName, String type) {
        if (serviceName.isEmpty() || type.isEmpty()) {
            throw ApiException.badRequest("serviceName and type are required");
        }
    }

    public List<TimePoint> series(UUID projectId, ProfileSeriesRequest request) {
        return profileReads.series(checked(projectId, request.selection()),
                new ProfileReads.Buckets(request.intervalMinutes(), request.normalize()));
    }

    public List<ProfileSeries> breakdown(UUID projectId, ProfileBreakdownRequest request) {
        ProfileSelection selection = request.selection();
        if (selection.serviceName().isEmpty() || selection.type().isEmpty() || request.dimension().isEmpty()) {
            throw ApiException.badRequest("serviceName, type and dimension are required");
        }
        return profileReads.breakdown(checked(projectId, selection),
                new ProfileReads.Buckets(request.intervalMinutes(), request.normalize()), request.dimension(), request.limit());
    }

    public FlameGraphResponse flameGraph(UUID projectId, ProfileStacksRequest request) {
        return FlameGraph.fold(profileReads.stacks(checked(projectId, request.selection())));
    }

    public List<ProfileFunctionResponse> topFunctions(UUID projectId, ProfileTopFunctionsRequest request) {
        int limit = request.limit() <= 0 ? USUAL_FUNCTIONS : Math.min(request.limit(), MAX_FUNCTIONS);
        return TopFunctions.of(profileReads.stacks(checked(projectId, request.selection())), limit);
    }

    /** The profile as the pprof file its tools read. */
    public byte[] pprof(UUID projectId, ProfileStacksRequest request) {
        List<StackValue> stacks = profileReads.stacks(checked(projectId, request.selection()));
        if (stacks.isEmpty()) {
            throw ApiException.notFound("no profile data for the selected range");
        }
        return PprofWriter.write(request.selection().type(), request.unit(), stacks);
    }

    private ProfileFilter checked(UUID projectId, ProfileSelection selection) {
        requireNamed(selection.serviceName(), selection.type());
        if (!areAllowed(projectId, selection.labels())) {
            throw ApiException.badRequest("label filter key is not in the project's profile label allowlist");
        }
        if (isLonger(selection.appVersion(), MAX_NAME_LENGTH) || isLonger(selection.serverName(), MAX_NAME_LENGTH)) {
            throw ApiException.badRequest("appVersion and serverName must be at most " + MAX_NAME_LENGTH + " characters");
        }
        return selection.toRead(projectId);
    }

    private boolean areAllowed(UUID projectId, Map<String, String> labels) {
        if (labels.isEmpty()) {
            return true;
        }
        LabelAllowlist allowlist = allowlist(projectId);
        return labels.keySet().stream().allMatch(key -> !isLonger(key, MAX_LABEL_KEY_LENGTH) && allowlist.allows(key));
    }

    private LabelAllowlist allowlist(UUID projectId) {
        return LabelAllowlist.of(projectCache.getById(projectId));
    }

    private static boolean isLonger(String text, int characters) {
        return text.codePointCount(0, text.length()) > characters;
    }
}
