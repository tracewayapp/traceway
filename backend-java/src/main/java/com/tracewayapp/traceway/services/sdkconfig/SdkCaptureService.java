package com.tracewayapp.traceway.services.sdkconfig;

import com.tracewayapp.traceway.db.AfterCommit;
import com.tracewayapp.traceway.dto.sdkconfig.SdkCaptureRequest;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.RawJson;
import com.tracewayapp.traceway.models.sdkconfig.SdkCapture;
import com.tracewayapp.traceway.repositories.transactional.SdkConfigRepository;
import com.tracewayapp.traceway.services.sdkconfig.document.CaptureActions;
import com.tracewayapp.traceway.services.sdkconfig.document.Condition;
import com.tracewayapp.traceway.services.sdkconfig.document.Conditions;
import com.tracewayapp.traceway.util.Strings;
import com.tracewayapp.traceway.util.Uuids;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Captures: for a while, one device, user or session uploads what it buffered and streams everything. */
@Service
public class SdkCaptureService {
    private static final int LIST_LIMIT = 50;
    private static final int MAX_ACTIVE = 20;
    private static final int MAX_MINUTES = 24 * 60;
    private static final int MAX_LOOKBACK_SECONDS = 24 * 60 * 60;
    private static final double DEFAULT_LOOKBACK_SECONDS = 600;
    private static final int MAX_KEY_BYTES = 128;
    private static final int MAX_VALUE_BYTES = 256;

    private final SdkConfigRepository sdkConfigRepository;
    private final SdkConfigCache sdkConfigCache;

    SdkCaptureService(SdkConfigRepository sdkConfigRepository, SdkConfigCache sdkConfigCache) {
        this.sdkConfigRepository = sdkConfigRepository;
        this.sdkConfigCache = sdkConfigCache;
    }

    /** The active captures first, then the most recent of the others. */
    public List<SdkCapture> list(UUID projectId) {
        return sdkConfigRepository.listCaptures(projectId, LIST_LIMIT);
    }

    @Transactional
    public SdkCapture start(UUID projectId, int userId, SdkCaptureRequest request) {
        Condition whom = condition(request.target());
        if (request.durationMinutes() < 1 || request.durationMinutes() > MAX_MINUTES) {
            throw ApiException.invalid("durationMinutes must be between 1 and " + MAX_MINUTES);
        }
        double lookback = Objects.requireNonNullElse(request.lookbackSeconds(), DEFAULT_LOOKBACK_SECONDS);
        if (lookback < 0 || lookback > MAX_LOOKBACK_SECONDS) {
            throw ApiException.invalid("lookbackSeconds must be between 0 and " + MAX_LOOKBACK_SECONDS);
        }
        sdkConfigRepository.lockProject(projectId);
        Instant now = Instant.now();
        if (sdkConfigRepository.listActiveCaptures(projectId, now).size() >= MAX_ACTIVE) {
            throw ApiException.invalid("a project can have at most " + MAX_ACTIVE + " active captures");
        }
        String label = Strings.trimSpace(request.label());
        SdkCapture capture = SdkCapture.started(Uuids.timeOrdered(), projectId,
                label.isEmpty() ? whom.key() + " = " + whom.value() : label, new Conditions(List.of(whom), null).toJson(),
                RawJson.of(new CaptureActions(lookback, List.of("*"), !Boolean.FALSE.equals(request.replay()))),
                now.plus(request.durationMinutes(), ChronoUnit.MINUTES), userId, now);
        sdkConfigRepository.createCapture(capture);
        changed(projectId);
        return capture;
    }

    private static Condition condition(SdkCaptureRequest.@Nullable Target target) {
        String key = target == null ? "" : attribute(target);
        String value = target == null ? "" : Strings.trimSpace(target.value());
        if (key.isEmpty() || value.isEmpty() || Strings.utf8Length(key) > MAX_KEY_BYTES
                || Strings.utf8Length(value) > MAX_VALUE_BYTES) {
            throw ApiException.invalid("target needs a kind (instance, user, session or attribute with a key) and a value");
        }
        return Condition.equalTo(key, value);
    }

    /** The attribute clients are matched on, {@code ""} for an unknown kind. */
    private static String attribute(SdkCaptureRequest.Target target) {
        return switch (target.kind()) {
            case "instance" -> SdkConfigService.INSTANCE_ID;
            case "user" -> "user.id";
            case "session" -> "session.id";
            case "attribute" -> target.key();
            default -> "";
        };
    }

    @Transactional
    public void cancel(UUID projectId, UUID id) {
        sdkConfigRepository.cancelCapture(projectId, id, Instant.now());
        changed(projectId);
    }

    private void changed(UUID projectId) {
        AfterCommit.run(() -> sdkConfigCache.invalidate(projectId));
    }
}
