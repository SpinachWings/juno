package juno.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import juno.store.Json;
import java.util.List;
import java.util.UUID;

/** A PR/MR an agent opened, as listed in the PRs tab (design §9). It stays until you close the entry. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PullRequestEntry {
    public String id = UUID.randomUUID().toString();
    public String agentId = "";
    public String agentName = "";
    /** {@code owner/repo} or {@code group/project}; blank when unknown. */
    public String repo = "";
    /** {@code #42} or {@code !42}; blank when the host's answer had none. */
    public String number = "";
    public String title = "";
    /** The branch the PR/MR comes from. */
    public String branch = "";
    public String url = "";
    public long openedAt;

    /**
     * Reads an entry from what the agent asked for and what the host answered. The host's answer wins; the arguments and
     * the agent's project fill what it lacks; {@code host} (e.g. {@code gitlab.example.com}, may be null) builds the link
     * when the answer has none. Never null.
     */
    public static PullRequestEntry fromOpen(Key.Kind kind, String host, JsonNode args, JsonNode result, Agent agent) {
        JsonNode answer = answer(result);
        PullRequestEntry e = new PullRequestEntry();
        e.agentId = agent.id;
        e.agentName = agent.name;
        e.openedAt = System.currentTimeMillis();
        boolean gitlab = kind == Key.Kind.GITLAB;
        String n = first(answer.path(gitlab ? "iid" : "number"), answer.path("number"), answer.path("iid"));
        // Where the link is varies by host and version (GitLab's MCP answer isn't documented): the usual fields at the
        // top, then anywhere in the answer, then any PR/MR link in its text.
        e.url = first(answer.path("html_url"), answer.path("web_url"), answer.path("webUrl"), linkField(answer),
                answer.path("url"));
        if (!isPrLink(e.url)) {
            String found = linkIn(result == null ? "" : result.toString());
            if (!found.isBlank() || e.url.isBlank() || !e.url.startsWith("http")) e.url = found;
        }
        if (n.isBlank()) { // GitHub's MCP answer can carry only the link
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("/(?:pull|merge_requests)/(\\d+)").matcher(e.url);
            if (m.find()) n = m.group(1);
        }
        e.number = n.isBlank() ? "" : (gitlab ? "!" : "#") + n;
        e.title = first(answer.path("title"), args.path("title"));
        e.branch = first(args.path(gitlab ? "source_branch" : "head"), answer.at("/head/ref"), answer.path("source_branch"));
        String repo = gitlab ? first(args.path("project_id")) : first(args.path("owner")) + "/" + first(args.path("repo"));
        e.repo = repo.equals("/") || repo.isBlank() || repo.matches("[0-9]+") ? repoOf(e.url) : repo; // a numeric id isn't a name
        // No web link in the answer (or only an API address): built from the host, the project and the number.
        if (!isPrLink(e.url) && host != null && !host.isBlank() && !e.repo.isBlank() && !n.isBlank()) {
            String base = host.startsWith("http") ? host : "https://" + host;
            base = base.replaceAll("/+$", "");
            e.url = gitlab ? base + "/" + e.repo + "/-/merge_requests/" + n : base + "/" + e.repo + "/pull/" + n;
        }
        return e;
    }

    /**
     * An entry for a PR/MR an agent opened some other way ({@code gh}, {@code glab}, a push) and named with
     * {@code add_pr} (design §9). {@code url} is a PR/MR link (see {@link #linkIn}).
     */
    public static PullRequestEntry fromLink(String url, String title, String branch, Agent agent) {
        PullRequestEntry e = new PullRequestEntry();
        e.agentId = agent.id;
        e.agentName = agent.name;
        e.openedAt = System.currentTimeMillis();
        e.url = url;
        e.repo = repoOf(url);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("/(pull|merge_requests)/(\\d+)").matcher(url);
        if (m.find()) e.number = (m.group(1).equals("pull") ? "#" : "!") + m.group(2);
        e.title = title == null ? "" : title.strip();
        e.branch = branch == null ? "" : branch.strip();
        return e;
    }

    /** {@code host/owner/repo} of a PR/MR link, lower case, to compare with a remote's; "" when it isn't one. */
    public static String repoKeyOfLink(String url) {
        String repo = repoOf(url);
        java.util.regex.Matcher h = java.util.regex.Pattern.compile("^https?://([^/:]+)").matcher(url);
        return repo.isBlank() || !h.find() ? "" : (h.group(1) + "/" + repo).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * {@code host/owner/repo} of a git remote ({@code https://host/owner/repo.git}, {@code git@host:owner/repo.git},
     * {@code ssh://git@host:22/owner/repo}), lower case; "" when it can't be read.
     */
    public static String repoKeyOfRemote(String remote) {
        String r = remote.strip().replaceFirst("\\.git/?$", "").replaceFirst("/$", "");
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^[a-z+]+://(?:[^@/]+@)?([^/:]+)(?::\\d+)?/(.+)$").matcher(r);
        if (m.find()) return (m.group(1) + "/" + m.group(2)).toLowerCase(java.util.Locale.ROOT);
        m = java.util.regex.Pattern.compile("^(?:[^@/]+@)?([^/:]+):(.+)$").matcher(r); // git@host:owner/repo
        return m.find() ? (m.group(1) + "/" + m.group(2)).toLowerCase(java.util.Locale.ROOT) : "";
    }

    /** {@code owner/repo} (or {@code group/project}) from a PR/MR link; "" when there is none. */
    static String repoOf(String url) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^https?://[^/]+/(.+?)(?:/-)?/(?:pull|merge_requests)/\\d+").matcher(url);
        return m.find() ? m.group(1) : "";
    }

    private static final java.util.regex.Pattern PR_LINK =
            java.util.regex.Pattern.compile("https?://[^\\s\"'<>()\\]]+/(?:-/)?(?:pull|merge_requests)/\\d+");

    private static boolean isPrLink(String url) {
        return PR_LINK.matcher(url).matches() && !url.contains("/api/v"); // an API address isn't a page
    }

    /** The first PR/MR link in some text; "" when there is none. */
    public static String linkIn(String text) {
        java.util.regex.Matcher m = PR_LINK.matcher(text);
        while (m.find()) if (isPrLink(m.group())) return m.group();
        return "";
    }

    /** A {@code web_url}/{@code html_url} anywhere in the answer (e.g. under a {@code merge_request} key), or null. */
    private static JsonNode linkField(JsonNode n) {
        if (n == null || !n.isContainerNode()) return null;
        for (String f : List.of("web_url", "html_url", "webUrl")) {
            JsonNode v = n.path(f);
            if (v.isTextual() && isPrLink(v.asText())) return v;
        }
        for (JsonNode c : n) {
            JsonNode v = linkField(c);
            if (v != null) return v;
        }
        return null;
    }

    /** The host's answer is JSON inside the first text block of the tool result (or the result itself). */
    private static JsonNode answer(JsonNode result) {
        if (result != null && result.path("structuredContent").isObject()) return result.path("structuredContent");
        String text = result == null ? "" : result.at("/content/0/text").asText("");
        if (!text.isBlank()) {
            try {
                return Json.MAPPER.readTree(text);
            } catch (java.io.IOException e) {
                // not JSON: fall through
            }
        }
        return result == null ? Json.MAPPER.createObjectNode() : result;
    }

    private static String first(JsonNode... nodes) {
        for (JsonNode n : nodes) if (n != null && !n.isMissingNode() && !n.isNull() && !n.asText("").isBlank()) return n.asText();
        return "";
    }
}
