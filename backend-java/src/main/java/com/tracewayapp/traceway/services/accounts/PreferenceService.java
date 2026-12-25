package com.tracewayapp.traceway.services.accounts;

import com.tracewayapp.traceway.dto.accounts.LanguagePreference;
import com.tracewayapp.traceway.dto.accounts.PreferencesResponse;
import com.tracewayapp.traceway.dto.accounts.SpanViewerPreference;
import com.tracewayapp.traceway.error.ApiException;
import com.tracewayapp.traceway.json.Json;
import com.tracewayapp.traceway.repositories.transactional.UserPreferenceRepository;
import com.tracewayapp.traceway.repositories.transactional.UserRepository;
import jakarta.validation.Validator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;

/** What people set for themselves in the dashboard, which follows them to every browser. */
@Service
public class PreferenceService {
    private static final String LANGUAGE = "language";
    private static final String SPAN_VIEWER = "span_viewer";

    private final UserPreferenceRepository userPreferenceRepository;
    private final UserRepository userRepository;
    private final Validator validator;

    PreferenceService(UserPreferenceRepository userPreferenceRepository, UserRepository userRepository, Validator validator) {
        this.userPreferenceRepository = userPreferenceRepository;
        this.userRepository = userRepository;
        this.validator = validator;
    }

    @Transactional
    public PreferencesResponse get(int userId) {
        requireAccount(userId);
        return new PreferencesResponse(stored(userId, LANGUAGE, LanguagePreference.class, LanguagePreference.DEFAULT),
                stored(userId, SPAN_VIEWER, SpanViewerPreference.class, SpanViewerPreference.DEFAULT));
    }

    /** What an older or newer version stored may not be a preference any more; then the default counts. */
    private <T> T stored(int userId, String key, Class<T> type, T otherwise) {
        return userPreferenceRepository.find(userId, key).map(json -> {
            try {
                T preference = Json.decode(json, type);
                return validator.validate(preference).isEmpty() ? preference : otherwise;
            } catch (JacksonException e) {
                return otherwise;
            }
        }).orElse(otherwise);
    }

    @Transactional
    public void setLanguage(int userId, LanguagePreference language) {
        store(userId, LANGUAGE, language);
    }

    @Transactional
    public void setSpanViewer(int userId, SpanViewerPreference spanViewer) {
        store(userId, SPAN_VIEWER, spanViewer);
    }

    private void store(int userId, String key, Object preference) {
        requireAccount(userId);
        userPreferenceRepository.upsert(userId, key, Json.encodeString(preference));
    }

    /** A session outlives its account. */
    private void requireAccount(int userId) {
        if (userRepository.findById(userId).isEmpty()) {
            throw ApiException.empty(401);
        }
    }
}
