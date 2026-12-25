package com.tracewayapp.traceway.dto.sso;

import java.util.List;
import java.util.Map;

/**
 * How people can sign in.
 *
 * @param providers      their names, as in the paths of the API
 * @param providerLabels what to call a provider whose name does not say it
 */
public record SignInOptionsResponse(List<String> providers, Map<String, String> providerLabels, boolean passwordLoginEnabled) {}
