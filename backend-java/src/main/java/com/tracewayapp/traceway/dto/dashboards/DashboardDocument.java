package com.tracewayapp.traceway.dto.dashboards;

import com.tracewayapp.traceway.json.OmitEmpty;
import com.tracewayapp.traceway.models.dashboards.Widget;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** A dashboard as a file, which one server exports and another imports. Its widgets are written as they are stored. */
public record DashboardDocument(int schemaVersion, String name, @OmitEmpty String description, @Nullable List<Widget> widgets) {}
