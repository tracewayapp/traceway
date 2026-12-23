package com.tracewayapp.traceway.mcp.catalog;

import com.tracewayapp.traceway.mcp.text.Knowledge;
import com.tracewayapp.traceway.mcp.text.Skill;
import com.tracewayapp.traceway.mcp.tools.Tool;
import com.tracewayapp.traceway.mcp.tools.Toolbox;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/** Everything one kind of server offers. It never changes while the process runs, so sessions share it. */
public final class Catalog {
    /**
     * @param write offers the tools that change something, with the guides to them
     * @param cloud offers AI SRE, which only Traceway Cloud runs
     */
    private record Edition(boolean write, boolean cloud) {}

    private static final Map<Edition, Catalog> EDITIONS = new ConcurrentHashMap<>();

    private final String instructions;
    private final Toolbox tools;
    private final Map<String, Resource> resources = new TreeMap<>();
    private final List<SkillEntry> skills = new ArrayList<>();

    public static Catalog of(boolean write, boolean cloud) {
        return EDITIONS.computeIfAbsent(new Edition(write, cloud), Catalog::new);
    }

    private Catalog(Edition edition) {
        String text = Knowledge.chunk("instructions.md");
        instructions = edition.write ? text + "\n\n" + Knowledge.chunk("write-instructions.md") : text;
        tools = new Toolbox(edition.write, edition.cloud);
        add(Documents.READ);
        if (edition.write) {
            add(Documents.WRITE);
        }
        if (edition.cloud) {
            add(List.of(Documents.AI_SRE));
        }
        for (Skill skill : Skill.all()) {
            if (edition.write || !skill.write()) {
                SkillEntry entry = SkillEntry.of(skill);
                skills.add(entry);
                add(entry.resources(skill));
            }
        }
    }

    private void add(List<Resource> more) {
        more.forEach(resource -> resources.put(resource.uri(), resource));
    }

    /** What a model is told when it connects. */
    public String instructions(String instanceUrl) {
        return instructions + "\n\nThe connected Traceway instance is " + instanceUrl
                + ". Dashboard URLs the user pastes should match this origin, and when citing a record for the user, link it there"
                + " (e.g. " + instanceUrl + "/issues/<hash>).";
    }

    public Collection<Tool> tools() {
        return tools.all();
    }

    /** Null when there is none of that name; so are the lookups below. */
    public Tool tool(String name) {
        return tools.named(name);
    }

    public Collection<Resource> resources() {
        return resources.values();
    }

    public Resource resource(String uri) {
        return resources.get(uri);
    }

    public List<Prompt> prompts() {
        return Prompt.ALL;
    }

    public Prompt prompt(String name) {
        return Prompt.ALL.stream().filter(prompt -> prompt.name().equals(name)).findFirst().orElse(null);
    }

    public List<SkillEntry> skills() {
        return skills;
    }

    public SkillEntry skill(String uri) {
        return skills.stream().filter(skill -> skill.uri().equals(uri)).findFirst().orElse(null);
    }
}
