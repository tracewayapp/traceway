package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.config.Config;
import com.tracewayapp.traceway.models.synthetics.StatusPage;
import com.tracewayapp.traceway.net.HostPort;
import com.tracewayapp.traceway.net.Url;
import com.tracewayapp.traceway.repositories.transactional.StatusPageRepository;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** The domains customers point at their public status page. */
@Service
public class StatusDomains {
    private static final String LABEL = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?";
    private static final Pattern DOMAIN = Pattern.compile(LABEL + "(\\." + LABEL + ")+");

    private final StatusPageRepository statusPageRepository;
    /** The host of {@code APP_BASE_URL}, or empty. */
    private final String dashboardHost;

    StatusDomains(StatusPageRepository statusPageRepository, Config config) {
        this.statusPageRepository = statusPageRepository;
        this.dashboardHost = hostOf(config.server().baseUrl());
    }

    public static boolean isDomain(String name) {
        return DOMAIN.matcher(name).matches();
    }

    /** Whether the dashboard answers on the domain, by its setting or because this request reached it there. */
    public boolean isDashboard(String domain, String requestHost) {
        return domain.equals(withoutPort(requestHost)) || domain.equals(dashboardHost);
    }

    /** The public page served on a Host header. */
    public Optional<StatusPage> pageOn(String requestHost) {
        String host = withoutPort(requestHost);
        if (!isDomain(host) || host.equals(dashboardHost)) {
            return Optional.empty();
        }
        return statusPageRepository.findPublicByCustomDomain(host);
    }

    private static String withoutPort(String host) {
        String name = host.strip().toLowerCase(Locale.ROOT);
        HostPort split = HostPort.split(name);
        return split == null ? name : split.host();
    }

    private static String hostOf(String url) {
        try {
            return Url.parse(url).hostname().toLowerCase(Locale.ROOT);
        } catch (Url.ParseException e) {
            return "";
        }
    }
}
