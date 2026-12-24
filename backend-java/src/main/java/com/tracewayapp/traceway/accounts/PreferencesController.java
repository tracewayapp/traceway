package com.tracewayapp.traceway.accounts;

import com.tracewayapp.traceway.auth.AuthContext;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.Ctx;
import com.tracewayapp.traceway.http.HttpException;
import com.tracewayapp.traceway.json.GoJson;
import com.tracewayapp.traceway.middleware.Bodies;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/** {@code user_preference.controller.go}: settings a user keeps across browsers. */
@Singleton
public final class PreferencesController {
    static final String SPAN_VIEWER = "span_viewer";
    static final String LANGUAGE = "language";
    /** Mirrors the locales of frontend/project.inlang/settings.json. */
    static final List<String> SUPPORTED_LOCALES = List.of("en", "zh-CN");

    private final UserPreferenceRepository userPreferenceRepository;

    @Inject
    PreferencesController(UserPreferenceRepository userPreferenceRepository) {
        this.userPreferenceRepository = userPreferenceRepository;
    }

    public record SpanViewer(String layout, boolean selfTime, boolean breakdown, boolean parentBox) {}

    public record Language(String locale) {}

    static boolean validLayout(String layout) {
        return layout.equals("tree") || layout.equals("flame");
    }

    static boolean validLocale(String locale) {
        return locale.isEmpty() || SUPPORTED_LOCALES.contains(locale);
    }

    static SpanViewer storedSpanViewer(String raw) {
        try {
            SpanViewer p = GoJson.decode(raw, SpanViewer.class);
            return validLayout(p.layout()) ? p : new SpanViewer("tree", false, false, false);
        } catch (Exception e) {
            return new SpanViewer("tree", false, false, false);
        }
    }

    static Language storedLanguage(String raw) {
        try {
            Language l = GoJson.decode(raw, Language.class);
            return validLocale(l.locale()) ? l : new Language("");
        } catch (Exception e) {
            return new Language("");
        }
    }

    public void get(Ctx c) {
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            throw HttpException.empty(401);
        }
        var repo = userPreferenceRepository;
        SpanViewer viewer = repo.find(Db.tx(c), userId, SPAN_VIEWER).map(PreferencesController::storedSpanViewer)
                .orElse(new SpanViewer("tree", false, false, false));
        Language language = repo.find(Db.tx(c), userId, LANGUAGE).map(PreferencesController::storedLanguage).orElse(new Language(""));
        c.json(200, GoJson.h("spanViewer", viewer, "language", language));
    }

    public void putSpanViewer(Ctx c) {
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            throw HttpException.empty(401);
        }
        SpanViewer pref = Bodies.bind(c, SpanViewer.class, "Invalid request body");
        if (!validLayout(pref.layout())) {
            throw HttpException.invalid("layout must be tree or flame");
        }
        userPreferenceRepository.upsert(Db.tx(c), userId, SPAN_VIEWER, GoJson.encodeString(pref), now());
        c.json(200, pref);
    }

    public void putLanguage(Ctx c) {
        int userId = AuthContext.userId(c);
        if (userId == 0) {
            throw HttpException.empty(401);
        }
        Language pref = Bodies.bind(c, Language.class, "Invalid request body");
        if (!validLocale(pref.locale())) {
            throw HttpException.invalid("locale must be empty (browser default) or one of " + String.join(", ", SUPPORTED_LOCALES));
        }
        userPreferenceRepository.upsert(Db.tx(c), userId, LANGUAGE, GoJson.encodeString(pref), now());
        c.json(200, pref);
    }

    /** {@code ruleTimestamp}: microsecond precision. */
    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
