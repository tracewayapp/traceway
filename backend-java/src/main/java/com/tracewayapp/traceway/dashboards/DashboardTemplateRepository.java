package com.tracewayapp.traceway.dashboards;

import com.tracewayapp.traceway.dashboards.DashboardModels.DashboardTemplate;
import com.tracewayapp.traceway.db.Repositories;
import java.util.List;
import java.util.Optional;
import org.jdbi.v3.core.Handle;

/** The marketplace: templates the migrations seed. */
public interface DashboardTemplateRepository {
    static DashboardTemplateRepository get() {
        return Repositories.get(DashboardTemplateRepository.class);
    }

    List<DashboardTemplate> findAll(Handle tx);

    Optional<DashboardTemplate> findByKey(Handle tx, String key);
}
