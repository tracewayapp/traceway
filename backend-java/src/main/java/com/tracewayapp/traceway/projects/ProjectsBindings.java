package com.tracewayapp.traceway.projects;

import dagger.Binds;

/** The repositories of projects in the main database. */
@dagger.Module
public abstract class ProjectsBindings {
    private ProjectsBindings() {}

    @Binds
    abstract ProjectRepository projectRepository(SqlProjectRepository implementation);
}
