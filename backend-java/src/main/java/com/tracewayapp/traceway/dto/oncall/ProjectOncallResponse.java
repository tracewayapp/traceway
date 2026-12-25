package com.tracewayapp.traceway.dto.oncall;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Who looks after a project, and who of them is on call. The two cases name their fields in the order clients know. */
public sealed interface ProjectOncallResponse {
    ProjectOncallResponse NO_TEAM = new Unowned(List.of(), List.of(), null);

    /** A project that a team owns. */
    record Owned(TeamResponse team, List<Schedule> schedules, List<OncallUserResponse> oncall)
            implements ProjectOncallResponse {}

    /** A project without a team, where every field is empty. */
    record Unowned(List<OncallUserResponse> oncall, List<Schedule> schedules, @Nullable TeamResponse team)
            implements ProjectOncallResponse {}

    record Schedule(int id, String name) {}
}
