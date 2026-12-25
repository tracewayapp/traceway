package com.tracewayapp.traceway.dto.accounts;

import com.tracewayapp.traceway.validation.OneOf;

/**
 * The language of the dashboard, in the shape it is sent, answered and stored.
 *
 * @param locale one of those in {@code frontend/project.inlang/settings.json}, or empty for what the browser asks for
 */
public record LanguagePreference(
        @OneOf(value = {"", "en", "zh-CN"}, message = "locale must be empty (browser default) or one of en, zh-CN")
        String locale) {
    public static final LanguagePreference DEFAULT = new LanguagePreference("");
}
