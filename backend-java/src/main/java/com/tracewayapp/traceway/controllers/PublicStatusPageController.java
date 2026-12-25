package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.synthetics.PublicStatusPageResponse;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.security.Anyone;
import com.tracewayapp.traceway.services.synthetics.PublicStatusPages;
import com.tracewayapp.traceway.services.synthetics.StatusPageService;
import com.tracewayapp.traceway.util.Sniff;
import com.tracewayapp.traceway.web.limits.RateLimited;
import java.util.Locale;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Status pages as their visitors see them. Unknown and private pages answer alike. */
@RestController
@RequestMapping("/api/status/{slug}")
@Anyone
class PublicStatusPageController {
    private static final String KEEP_LOGO = "public, max-age=300";

    private final PublicStatusPages publicStatusPages;
    private final StatusPageService statusPageService;

    PublicStatusPageController(PublicStatusPages publicStatusPages, StatusPageService statusPageService) {
        this.publicStatusPages = publicStatusPages;
        this.statusPageService = statusPageService;
    }

    @GetMapping
    @RateLimited(calls = 30)
    PublicStatusPageResponse show(@PathVariable String slug) {
        return publicStatusPages.find(slug.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> ApiException.notFound("Status page not found"));
    }

    @GetMapping("/logo")
    @RateLimited(calls = 60)
    ResponseEntity<byte[]> logo(@PathVariable String slug) {
        byte[] logo = statusPageService.publicLogo(slug.toLowerCase(Locale.ROOT))
                .orElseThrow(() -> ApiException.notFound("Not found"));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, KEEP_LOGO)
                .header(HttpHeaders.CONTENT_TYPE, Sniff.contentType(logo)).body(logo);
    }
}
