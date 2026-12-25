package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.savedfilters.SavedFilterCreateRequest;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterListResponse;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterResponse;
import com.tracewayapp.traceway.dto.savedfilters.SavedFilterUpdateRequest;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.savedfilters.SavedFilterService;
import com.tracewayapp.traceway.web.argument.PathId;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Saved filters of the dashboard pages. Personal ones need no write access to the project; the service checks shared ones. */
@RestController
@RequestMapping("/api/saved-filters")
@ProjectAccess
class SavedFilterController {
    private final SavedFilterService savedFilterService;

    SavedFilterController(SavedFilterService savedFilterService) {
        this.savedFilterService = savedFilterService;
    }

    @GetMapping
    SavedFilterListResponse list(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestParam(defaultValue = "") String page) {
        return SavedFilterListResponse.of(savedFilterService.list(projectId, userId, page));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    SavedFilterResponse create(@CurrentProject UUID projectId, @CurrentUser int userId,
            @RequestBody SavedFilterCreateRequest request) {
        return SavedFilterResponse.of(savedFilterService.create(projectId, userId, request));
    }

    @PutMapping("/{id}")
    SavedFilterResponse update(@CurrentProject UUID projectId, @CurrentUser int userId,
            @PathId("saved filter id") int id, @RequestBody SavedFilterUpdateRequest request) {
        return SavedFilterResponse.of(savedFilterService.update(projectId, userId, id, request));
    }

    /** Answers an empty object. */
    @DeleteMapping("/{id}")
    Map<String, Object> delete(@CurrentProject UUID projectId, @CurrentUser int userId,
            @PathId("saved filter id") int id) {
        savedFilterService.delete(projectId, userId, id);
        return Map.of();
    }
}
