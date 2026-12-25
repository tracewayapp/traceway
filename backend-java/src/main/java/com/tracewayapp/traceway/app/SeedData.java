package com.tracewayapp.traceway.app;

import java.util.List;

/**
 * The first user and projects of a server inside another application.
 *
 * @param user null for a server without a first user, and then without projects
 */
public record SeedData(User user, List<Project> projects, String serverUrl) {
    public record User(String email, String password) {}

    /** @param sourceMapToken empty for a project that uploads no build artifacts */
    public record Project(String name, String framework, String token, String sourceMapToken) {}
}
