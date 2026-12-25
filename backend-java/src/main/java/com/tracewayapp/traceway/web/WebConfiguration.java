package com.tracewayapp.traceway.web;

import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.monitoring.MonitoringInterceptor;
import com.tracewayapp.traceway.security.AccessInterceptor;
import com.tracewayapp.traceway.util.Uuids;
import com.tracewayapp.traceway.web.json.ApiJsonConverter;
import com.tracewayapp.traceway.web.limits.AdmissionInterceptor;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.format.FormatterRegistry;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

/** What Spring MVC does differently for this API: its JSON, its credentials and its parameters. */
@Configuration(proxyBeanMethods = false)
class WebConfiguration implements WebMvcConfigurer {
    private final MonitoringInterceptor monitoring;
    private final AccessInterceptor access;
    private final AdmissionInterceptor admission;
    private final List<HandlerMethodArgumentResolver> arguments;

    WebConfiguration(MonitoringInterceptor monitoring, AccessInterceptor access, AdmissionInterceptor admission,
            List<HandlerMethodArgumentResolver> arguments) {
        this.monitoring = monitoring;
        this.access = access;
        this.admission = admission;
        this.arguments = arguments;
    }

    @Bean
    static JsonMapper jsonMapper() {
        return Json.MAPPER;
    }

    /** In this order: a refused request is monitored too, and only one with a credential takes up a place in the queue. */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(monitoring);
        registry.addInterceptor(access);
        registry.addInterceptor(admission);
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.addAll(arguments);
    }

    @Override
    public void configureMessageConverters(HttpMessageConverters.ServerBuilder converters) {
        converters.withJsonConverter(new ApiJsonConverter());
    }

    /** The API speaks JSON whatever the client says it accepts. */
    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer negotiation) {
        negotiation.strategies(List.of(_ -> List.of(MediaType.ALL)));
    }

    @Override
    public void addFormatters(FormatterRegistry registry) {
        registry.addConverter(String.class, Instant.class, text -> text.isEmpty() ? null : Json.parseTime(text).toInstant());
        registry.addConverter(String.class, UUID.class, WebConfiguration::uuid);
    }

    private static UUID uuid(String text) {
        UUID id = Uuids.parse(text);
        if (id == null && !text.isEmpty()) {
            throw new IllegalArgumentException("not a UUID");
        }
        return id;
    }
}
