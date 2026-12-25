package com.tracewayapp.traceway.models.accounts;

/** What a person names when they set up their organization; the last two are empty or describe its first project. */
public record NewOrganization(String name, String timezone, String projectName, String framework) {
    public boolean hasProject() {
        return !projectName.isEmpty() || !framework.isEmpty();
    }
}
