package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckOverviewRequest;
import com.tracewayapp.traceway.dto.synthetics.CheckOverviewResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckResultResponse;
import com.tracewayapp.traceway.dto.synthetics.CheckResultsRequest;
import com.tracewayapp.traceway.dto.synthetics.CheckSeriesRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.models.synthetics.CheckResult;
import com.tracewayapp.traceway.models.synthetics.CheckStatus;
import com.tracewayapp.traceway.models.synthetics.SyntheticCheck;
import com.tracewayapp.traceway.repositories.telemetry.CheckResultRepository;
import com.tracewayapp.traceway.repositories.transactional.SyntheticCheckRepository;
import com.tracewayapp.traceway.services.telemetry.RecentRange;
import com.tracewayapp.traceway.storage.ObjectStore;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** The history of monitors: what their runs found, and the files failed browser runs left. */
@Service
public class CheckResultService {
    private static final Set<String> STATUS_FILTERS = Set.of("", CheckStatus.UP, CheckStatus.DOWN, CheckStatus.MISSED);
    private static final int DEFAULT_INTERVAL = 5;
    private static final int MAX_INTERVAL = 1440;

    private final SyntheticCheckRepository syntheticCheckRepository;
    private final CheckResultRepository checkResultRepository;
    private final ObjectStore objectStore;

    CheckResultService(SyntheticCheckRepository syntheticCheckRepository, CheckResultRepository checkResultRepository,
            ObjectStore objectStore) {
        this.syntheticCheckRepository = syntheticCheckRepository;
        this.checkResultRepository = checkResultRepository;
        this.objectStore = objectStore;
    }

    public CheckOverviewResponse overview(UUID projectId, CheckOverviewRequest request) {
        RecentRange range = RecentRange.of(request.fromDate(), request.toDate());
        List<SyntheticCheck> checks = syntheticCheckRepository.findByProject(projectId);
        Map<Integer, CheckResult.Aggregates> aggregates =
                checkResultRepository.aggregatesByProject(projectId, range.from(), range.to());
        return new CheckOverviewResponse(checks.stream()
                .map(check -> new CheckOverviewResponse.Row(CheckResponse.of(check), aggregates.get(check.id()))).toList());
    }

    public PageResponse<CheckResultResponse> results(UUID projectId, int checkId, CheckResultsRequest request) {
        RecentRange range = RecentRange.of(request.fromDate(), request.toDate());
        if (!STATUS_FILTERS.contains(request.status())) {
            throw ApiException.badRequest("Invalid status filter");
        }
        PageRequest page = request.pagination();
        CheckResultRepository.Page found = checkResultRepository.findByCheck(projectId, checkId, range.from(), range.to(),
                request.status(), page.pageSize(), page.offset());
        return PageResponse.of(found.entries().stream().map(CheckResultResponse::of).toList(), page, found.total());
    }

    public List<CheckResult.SeriesPoint> series(UUID projectId, int checkId, CheckSeriesRequest request) {
        RecentRange range = RecentRange.of(request.fromDate(), request.toDate());
        int interval = request.intervalMinutes() < 1 ? DEFAULT_INTERVAL : Math.min(request.intervalMinutes(), MAX_INTERVAL);
        return checkResultRepository.seriesByCheck(projectId, checkId, range.from(), range.to(), interval);
    }

    public byte[] screenshot(UUID projectId, String key) {
        return file(projectId, key, "", "Invalid screenshot key", "Screenshot not found");
    }

    public byte[] output(UUID projectId, String key) {
        return file(projectId, key, ".log", "Invalid output key", "Output not found");
    }

    /** The key comes from the client, so it has to lie under the project the client may read. */
    private byte[] file(UUID projectId, String key, String suffix, String invalid, String missing) {
        if (!key.startsWith("synthetics/" + projectId + "/") || key.contains("..") || !key.endsWith(suffix)) {
            throw ApiException.badRequest(invalid);
        }
        try {
            return objectStore.read(key);
        } catch (IOException e) {
            throw ApiException.notFound(missing);
        }
    }
}
