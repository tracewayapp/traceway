package com.tracewayapp.traceway.mcp.tools;

import com.tracewayapp.traceway.json.Nullable;
import com.tracewayapp.traceway.mcp.api.ApiException;
import com.tracewayapp.traceway.mcp.json.Description;
import com.tracewayapp.traceway.mcp.json.Embedded;
import com.tracewayapp.traceway.mcp.json.GoStruct;
import com.tracewayapp.traceway.mcp.json.Required;
import com.tracewayapp.traceway.mcp.json.ToolInput;

import java.util.List;
import java.util.Map;

/** Post-mortem documents. */
final class PostMortemTools {
    static final List<Tool> READ = List.of(
            Tool.passThrough("list_post_mortems", Effect.READ, """
                    List the project's post-mortems, newest first. search matches title, content and tags; tags \
                    are ANDed.""",
                    ListPostMortems.class, PostMortemTools::list),
            Tool.passThrough("get_post_mortem", Effect.READ, """
                    Get one post-mortem by numeric id: title, markdown content, tags, the linked incident and \
                    author names.""",
                    PostMortemId.class, PostMortemTools::get));

    static final List<Tool> WRITE = List.of(
            Tool.passThrough("create_post_mortem", Effect.ADDITIVE, """
                    Create a post-mortem document in the project. content_md is markdown. incident_id optionally \
                    links the incident it covers (one post-mortem per incident). MUTATING: the document is \
                    visible to the team.""",
                    CreatePostMortem.class, PostMortemTools::create),
            Tool.passThrough("update_post_mortem", Effect.IDEMPOTENT, """
                    Update a post-mortem. Only the fields you pass change; content_md replaces the whole body, \
                    so read it with get_post_mortem, send the full revised text, and pass that read's updatedAt \
                    as expected_updated_at. If someone edited the document since that read, the call fails with \
                    a 409 conflict instead of overwriting their change: read it again and reapply. Every edit is \
                    recorded in the post-mortem's activity log. MUTATING.""",
                    UpdatePostMortem.class, PostMortemTools::update));

    private static final String PATH = "/api/post-mortems";

    private PostMortemTools() {}

    @ToolInput
    @GoStruct("mcpserver.listPostMortemsIn")
    record ListPostMortems(
            @Embedded ProjectIn project,
            @Embedded PageIn paging,
            @Description("Matches title, content and tags.") String search,
            @Description("Only post-mortems carrying every one of these tags.") List<String> tags) {}

    private static Map<String, Object> list(ToolCall call, ListPostMortems in) throws ToolException, ApiException {
        String project = in.project.id();
        PageIn.Page page = in.paging.resolve();
        StringBuilder path = new StringBuilder(ToolCall.in(project, PATH))
                .append("&page=").append(page.page()).append("&pageSize=").append(page.pageSize());
        if (!in.search.isEmpty()) {
            path.append("&search=").append(ToolCall.escape(in.search));
        }
        for (String tag : in.tags == null ? List.<String>of() : in.tags) {
            path.append("&tag=").append(ToolCall.escape(tag));
        }
        return call.rawGet(path.toString());
    }

    @ToolInput
    @GoStruct("mcpserver.postMortemIdIn")
    record PostMortemId(
            @Embedded ProjectIn project,
            @Description("The post-mortem's numeric id, from list_post_mortems or a /monitors/post-mortems/<id> URL.")
            @Required long id) {}

    private static Map<String, Object> get(ToolCall call, PostMortemId in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        return call.rawGet(ToolCall.in(project, PATH + "/" + in.id));
    }

    @ToolInput
    @GoStruct("mcpserver.createPostMortemIn")
    record CreatePostMortem(
            @Embedded ProjectIn project,
            @Description("Document title, required.") @Required String title,
            @Description("""
                    Markdown body. A good post-mortem covers summary, impact, timeline (UTC), root cause, \
                    resolution and follow-up actions.""")
            String contentMd,
            @Description("Short labels such as database or deploy.") List<String> tags,
            @Description("Optional incident to link, from get_check incidents. One post-mortem per incident.")
            long incidentId) {}

    private static Map<String, Object> create(ToolCall call, CreatePostMortem in) throws ToolException, ApiException {
        String path = in.project.path(PATH);
        if (in.title.isEmpty()) {
            throw ToolException.usage("title is required");
        }
        return call.rawPost(path, document(in.title, in.contentMd, in.tags, in.incidentId > 0 ? in.incidentId : null));
    }

    private static Fields document(String title, String content, List<String> tags, Long incidentId) {
        return new Fields().set("title", title).set("contentMd", content).set("tags", tags == null ? List.of() : tags)
                .set("incidentId", incidentId);
    }

    @ToolInput
    @GoStruct("mcpserver.updatePostMortemIn")
    record UpdatePostMortem(
            @Embedded ProjectIn project,
            @Description("The post-mortem's numeric id.") @Required long id,
            @Description("New title.") @Nullable String title,
            @Description("New markdown body, replacing the whole document. Requires expected_updated_at.")
            @Nullable String contentMd,
            @Description("New tag list, replacing the old one.") @Nullable List<String> tags,
            @Description("Link this incident.") long incidentId,
            @Description("Remove the incident link.") boolean unlinkIncident,
            @Description("""
                    The updatedAt of the version your edit is based on, exactly as get_post_mortem returned it. \
                    If the document changed since, the update fails with a 409 instead of overwriting that \
                    change.""")
            String expectedUpdatedAt) {}

    /** The document as the API returns it. */
    record Stored(String title, String contentMd, List<String> tags, @Nullable Long incidentId, String updatedAt) {}

    /**
     * The API replaces the whole document, so the fields the caller leaves out are read back first. The update is
     * refused when the document changed since the revision the caller names, or since that read.
     */
    private static Map<String, Object> update(ToolCall call, UpdatePostMortem in) throws ToolException, ApiException {
        String project = in.project.id();
        ToolCall.positive("id", in.id);
        if (in.contentMd != null && in.expectedUpdatedAt.isEmpty()) {
            throw ToolException.usage("content_md replaces the whole body, so expected_updated_at is required: pass the"
                    + " updatedAt from the get_post_mortem your revision is based on");
        }
        if (in.incidentId > 0 && in.unlinkIncident) {
            throw ToolException.usage("pass incident_id or unlink_incident, not both");
        }
        String path = ToolCall.in(project, PATH + "/" + in.id);
        Stored current = call.api().get(path, Stored.class);
        Long incident = in.unlinkIncident ? null : in.incidentId > 0 ? (Long) in.incidentId : current.incidentId;
        Fields document = document(in.title == null ? current.title : in.title,
                in.contentMd == null ? current.contentMd : in.contentMd, in.tags == null ? current.tags : in.tags, incident)
                .setUnlessEmpty("expectedUpdatedAt", in.expectedUpdatedAt.isEmpty() ? current.updatedAt : in.expectedUpdatedAt);
        return call.api().raw("PUT", path, document);
    }
}
