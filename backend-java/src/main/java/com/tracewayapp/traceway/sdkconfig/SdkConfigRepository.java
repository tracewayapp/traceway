package com.tracewayapp.traceway.sdkconfig;

import com.tracewayapp.traceway.db.Repositories;
import com.tracewayapp.traceway.sdkconfig.CaptureProgressRecorder.Stage;
import org.jdbi.v3.core.Handle;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The rules and captures of remote SDK config. Every write tells the other replicas when it commits. */
public interface SdkConfigRepository {
    static SdkConfigRepository get() {
        return Repositories.get(SdkConfigRepository.class);
    }

    /** Holds other writers of the project's configuration off until the transaction ends. */
    void lockProject(Handle tx, UUID projectId);

    List<SdkConfigRule> listRules(Handle tx, UUID projectId);

    Optional<SdkConfigRule> findRule(Handle tx, UUID projectId, long id);

    /** Stores a rule, whose id is ignored, and returns it with the id it got. */
    SdkConfigRule createRule(Handle tx, SdkConfigRule rule);

    void updateRule(Handle tx, SdkConfigRule rule);

    void deleteRule(Handle tx, UUID projectId, long id);

    /** Gives the rules the order of the list. */
    void setPositions(Handle tx, UUID projectId, List<Long> ids);

    /** Active captures first, then the most recent of the others. */
    List<SdkCapture> listCaptures(Handle tx, UUID projectId, int limit);

    List<SdkCapture> listActiveCaptures(Handle tx, UUID projectId, Instant now);

    void createCapture(Handle tx, SdkCapture capture);

    void cancelCapture(Handle tx, UUID projectId, UUID id, Instant at);

    /** Notes the first time a client reached the stage; it never extends or revives a capture. */
    void markCaptureProgress(Handle tx, UUID projectId, UUID id, Stage stage, Instant at);
}
