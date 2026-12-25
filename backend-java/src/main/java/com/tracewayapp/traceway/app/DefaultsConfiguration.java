package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.db.AsyncInserts;
import com.tracewayapp.traceway.services.accounts.PlanLimits;
import com.tracewayapp.traceway.services.ingest.IngestPermission;
import com.tracewayapp.traceway.services.ingest.IngestPlan;
import com.tracewayapp.traceway.web.limits.IngestSlots;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Fallback;

/**
 * What an application that adds to the server may decide, for the server on its own. The names leave the plain ones to the
 * application.
 */
@Configuration(proxyBeanMethods = false)
class DefaultsConfiguration {
    @Bean
    @Fallback
    PlanLimits defaultPlanLimits() {
        return new PlanLimits() { };
    }

    @Bean
    @Fallback
    IngestPlan defaultIngestPlan() {
        return _ -> IngestPermission.ALL;
    }

    @Bean
    @Fallback
    IngestSlots defaultIngestSlots() {
        return IngestSlots.DEFAULT;
    }

    @Bean
    @Fallback
    AsyncInserts defaultAsyncInserts() {
        return AsyncInserts.OFF;
    }
}
