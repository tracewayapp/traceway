package com.tracewayapp.traceway.controllers;

import com.tracewayapp.traceway.dto.DeletedResponse;
import com.tracewayapp.traceway.dto.PageRequest;
import com.tracewayapp.traceway.dto.PageResponse;
import com.tracewayapp.traceway.dto.synthetics.PostMortemActivityResponse;
import com.tracewayapp.traceway.dto.synthetics.PostMortemDetailResponse;
import com.tracewayapp.traceway.dto.synthetics.PostMortemRequest;
import com.tracewayapp.traceway.dto.synthetics.PostMortemResponse;
import com.tracewayapp.traceway.dto.synthetics.PostMortemSummaryResponse;
import com.tracewayapp.traceway.security.AgentAccess;
import com.tracewayapp.traceway.security.CurrentProject;
import com.tracewayapp.traceway.security.CurrentUser;
import com.tracewayapp.traceway.security.ProjectAccess;
import com.tracewayapp.traceway.services.synthetics.PostMortemService;
import com.tracewayapp.traceway.web.argument.PathId;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The post-mortems of a project. */
@RestController
@RequestMapping("/api/post-mortems")
@ProjectAccess
class PostMortemController {
    private final PostMortemService postMortemService;

    PostMortemController(PostMortemService postMortemService) {
        this.postMortemService = postMortemService;
    }

    /** @param query read as a whole, because Spring would split a single {@code tag} at its commas */
    @GetMapping
    @AgentAccess
    PageResponse<PostMortemSummaryResponse> list(@CurrentProject UUID projectId, @RequestParam(defaultValue = "") String search,
            @RequestParam MultiValueMap<String, String> query, PageRequest page) {
        return postMortemService.list(projectId, search, query.getOrDefault("tag", List.of()), page);
    }

    @PostMapping
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    PostMortemResponse create(@CurrentProject UUID projectId, @CurrentUser int userId, @RequestBody PostMortemRequest request) {
        return PostMortemResponse.of(postMortemService.create(projectId, userId, request));
    }

    @GetMapping("/{id}")
    @AgentAccess
    PostMortemDetailResponse get(@CurrentProject UUID projectId, @PathId(value = "post-mortem id", min = 1) int id) {
        return PostMortemDetailResponse.of(postMortemService.get(projectId, id));
    }

    @PutMapping("/{id}")
    @AgentAccess(write = true)
    @ProjectAccess(write = true)
    PostMortemDetailResponse update(@CurrentProject UUID projectId, @CurrentUser int userId,
            @PathId(value = "post-mortem id", min = 1) int id, @RequestBody PostMortemRequest request) {
        return PostMortemDetailResponse.of(postMortemService.update(projectId, id, userId, request));
    }

    @DeleteMapping("/{id}")
    @ProjectAccess(write = true)
    DeletedResponse delete(@CurrentProject UUID projectId, @PathId(value = "post-mortem id", min = 1) int id) {
        postMortemService.delete(projectId, id);
        return DeletedResponse.DONE;
    }

    @GetMapping("/{id}/activity")
    @AgentAccess
    PostMortemActivityResponse activity(@CurrentProject UUID projectId, @PathId(value = "post-mortem id", min = 1) int id) {
        return PostMortemActivityResponse.of(postMortemService.activity(projectId, id));
    }
}
