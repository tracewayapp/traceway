package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.config.SyntheticsSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The settings of monitors. */
@Configuration(proxyBeanMethods = false)
class SyntheticsConfiguration {
    @Bean
    SyntheticsSettings syntheticsSettings(Config config) {
        return config.synthetics();
    }
}
