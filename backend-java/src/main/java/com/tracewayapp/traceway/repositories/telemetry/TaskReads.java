package com.tracewayapp.traceway.repositories.telemetry;

import com.tracewayapp.traceway.models.telemetry.Page;
import com.tracewayapp.traceway.models.telemetry.Task;
import com.tracewayapp.traceway.models.telemetry.TaskStats;
import com.tracewayapp.traceway.models.telemetry.TaskSummary;
import com.tracewayapp.traceway.models.telemetry.search.NameFilter;
import com.tracewayapp.traceway.models.telemetry.search.SortOrder;
import com.tracewayapp.traceway.models.telemetry.search.Window;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** The reads over tasks_v2. */
public interface TaskReads {

    Page<Task> list(Window window, Page.Request page, String orderBy);

    Page<TaskStats> grouped(Window window, NameFilter filter, Page.Request page, SortOrder order);

    Page<Task> ofTask(Window window, String task, Page.Request page, SortOrder order);

    TaskSummary stats(Window window, String task);

    /** Looks within a day of {@code recordedAt}, or everywhere when it is null. */
    Optional<Task> find(UUID projectId, UUID id, Instant recordedAt);

    /** The runs that belong to a trace, in any of the projects, oldest first. */
    List<Task> ofTrace(String traceId, List<UUID> projectIds, Instant recordedAt);
}
