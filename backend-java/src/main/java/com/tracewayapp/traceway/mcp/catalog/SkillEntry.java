package com.tracewayapp.traceway.mcp.catalog;

import com.tracewayapp.traceway.mcp.text.Skill;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * A skill as the Skills extension lists it (SEP-2640): the frontmatter of its {@code SKILL.md} and its files with
 * digests, which hosts verify their reads against and bind the user's approval to.
 */
public record SkillEntry(String uri, Map<String, Object> frontmatter, List<File> resources) {

    public record File(String uri, String digest, int size) {}

    private static final String BODY = "SKILL.md";

    static SkillEntry of(Skill skill) {
        List<File> files = new ArrayList<>();
        for (Skill.File file : skill.files()) {
            byte[] content = file.content().getBytes(StandardCharsets.UTF_8);
            files.add(new File(uri(skill, file.path()), "sha256:" + sha256(content), content.length));
        }
        return new SkillEntry(uri(skill, BODY), frontmatter(skill), files);
    }

    /** The files as resources; {@code SKILL.md} carries the skill's own name and description. */
    List<Resource> resources(Skill skill) {
        return skill.files().stream().map(file -> file.path().equals(BODY)
                ? Resource.markdown(uri(skill, BODY), (String) frontmatter.get("name"), (String) frontmatter.get("description"), file.content())
                : Resource.markdown(uri(skill, file.path()), skill.name() + "/" + file.path(), "", file.content())).toList();
    }

    private static String uri(Skill skill, String path) {
        return "skill://" + skill.name() + "/" + path;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> frontmatter(Skill skill) {
        String text = skill.files().getFirst().content();
        int end = text.indexOf("\n---\n");
        if (!text.startsWith("---\n") || end < 0) {
            throw new IllegalStateException("skill " + skill.name() + " has no frontmatter");
        }
        return (Map<String, Object>) new Load(LoadSettings.builder().build()).loadFromString(text.substring(4, end));
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
