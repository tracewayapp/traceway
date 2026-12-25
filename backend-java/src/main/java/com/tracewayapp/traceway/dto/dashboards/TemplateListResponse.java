package com.tracewayapp.traceway.dto.dashboards;

import java.util.List;

/** The templates of the gallery that match a search. */
public record TemplateListResponse(List<TemplateSummary> templates) {}
