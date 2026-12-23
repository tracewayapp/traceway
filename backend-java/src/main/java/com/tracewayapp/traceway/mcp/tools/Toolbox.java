package com.tracewayapp.traceway.mcp.tools;

import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/** The tools a server offers, in the order they are listed. */
public final class Toolbox {
    private final Map<String, Tool> tools = new TreeMap<>();

    /**
     * @param write adds the tools that change something
     * @param cloud adds the tools of AI SRE, which only Traceway Cloud runs
     */
    public Toolbox(boolean write, boolean cloud) {
        Stream.of(ProjectTools.READ, ExceptionTools.READ, LogTools.READ, EndpointTools.READ, MetricTools.READ,
                TraceTools.READ, SessionTools.READ, PageTools.READ, AlertRuleTools.READ, CheckTools.READ,
                PostMortemTools.READ, SdkConfigTools.READ, DashboardTools.READ, AlertingTools.READ).forEach(this::add);
        if (cloud) {
            add(SreTools.READ);
        }
        if (write) {
            Stream.of(ExceptionTools.WRITE, EndpointTools.WRITE, PageTools.WRITE, AlertRuleTools.WRITE, CheckTools.WRITE,
                    PostMortemTools.WRITE, SdkConfigTools.WRITE, DashboardTools.WRITE, TokenTools.WRITE,
                    AlertingTools.WRITE).forEach(this::add);
        }
        if (write && cloud) {
            add(SreTools.WRITE);
        }
    }

    private void add(Collection<Tool> more) {
        more.forEach(tool -> tools.put(tool.name(), tool));
    }

    public Collection<Tool> all() {
        return tools.values();
    }

    /** Null when the server has no tool of that name. */
    public Tool named(String name) {
        return tools.get(name);
    }
}
