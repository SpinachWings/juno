package juno.comms;

import com.fasterxml.jackson.databind.JsonNode;
import juno.model.Key;
import java.util.ArrayList;
import java.util.List;

/**
 * What Juno knows about the host's MCP tools (design §6.3). Agents run the read-only tools without asking; every other
 * tool of the host's server makes Claude Code ask the user, as it would for any MCP tool. The proxy itself decides
 * nothing: it hides the token, marks replies and notes opened PRs/MRs.
 */
public final class HostActions {
    private HostActions() {}

    /** The read-only tools of one host, by their names on the host's server. */
    public static List<String> readTools(Key.Kind kind) {
        if (kind == Key.Kind.GITLAB) {
            return List.of("get_merge_request", "get_issue", "list_issues", "list_merge_requests", "get_project");
        }
        return List.of("pull_request_read", "issue_read", "list_issues", "search_issues", "list_pull_requests",
                "search_pull_requests", "get_file_contents", "list_commits", "get_commit", "list_branches");
    }

    /** Claude Code rules allowing one host server's read-only tools ({@code server}: {@code github} / {@code gitlab}). */
    public static List<String> readRules(String server, Key.Kind kind) {
        List<String> out = new ArrayList<>();
        for (String t : readTools(kind)) out.add("mcp__" + server + "__" + t);
        return out;
    }

    /** Whether the call opens a PR/MR (the PRs tab gets an entry when it succeeds). */
    public static boolean isOpen(Key.Kind kind, String tool, JsonNode args) {
        if (kind == Key.Kind.GITLAB) {
            return tool.equals("create_merge_request")
                    || (tool.equals("save_merge_request") && args.path("merge_request_iid").asText("").isBlank());
        }
        return tool.equals("create_pull_request");
    }

    /** The argument holding text people will read as the agent's reply, or null: it must carry the marker. */
    public static String commentField(Key.Kind kind, String tool, JsonNode args) {
        if (kind == Key.Kind.GITLAB) {
            if (tool.equals("save_note")) return "body";
            return tool.equals("save_merge_request_review") && "reply_discussion".equals(args.path("method").asText(""))
                    ? "note" : null;
        }
        return tool.equals("add_reply_to_pull_request_comment") ? "body" : null;
    }
}
