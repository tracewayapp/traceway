package com.tracewayapp.traceway.models.projects;

/** A project and the role a user has in it, which an override for the project may set. */
public record UserProject(Project project, String role) {}
