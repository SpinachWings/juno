package juno.model;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Save-time checks for the Settings tabs. Each returns human-readable problems; empty = valid. */
public final class Validation {
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]+(:\\d+)?");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private Validation() {}

    public static List<String> key(Key k, List<Key> others, boolean tokenGiven, String envName) {
        List<String> errors = new ArrayList<>();
        if (k.label == null || k.label.isBlank()) errors.add("Give the key a label.");
        else if (others.stream().anyMatch(o -> !o.id.equals(k.id) && o.label.equalsIgnoreCase(k.label.trim())))
            errors.add("Another key is already called " + k.label.trim() + ".");
        if (k.host == null || !HOST.matcher(k.host.trim()).matches()) errors.add("Enter a host such as " + k.kind.defaultHost + ".");
        if (envName != null && !envName.isBlank() && !ENV_NAME.matcher(envName.trim()).matches())
            errors.add("Environment variable names use letters, digits and underscores.");
        boolean hasToken = tokenGiven || (envName != null && !envName.isBlank())
                || (k.token != null && !k.token.isBlank());
        if (!hasToken) errors.add("Enter a token (or the name of an environment variable that holds it).");
        boolean oneIdentity = (k.gitName == null || k.gitName.isBlank()) == (k.gitEmail == null || k.gitEmail.isBlank());
        if (!oneIdentity) errors.add("Set both the git author name and email, or neither.");
        if (k.mcpUrlOverride != null && !k.mcpUrlOverride.isBlank() && !k.mcpUrlOverride.trim().startsWith("http"))
            errors.add("The MCP URL override must start with http:// or https://.");
        return errors;
    }

    /** A GitLab key's second token (design §5.3). */
    public static List<String> gitToken(Key k, boolean tokenGiven, String envName) {
        List<String> errors = new ArrayList<>();
        if (envName != null && !envName.isBlank() && !ENV_NAME.matcher(envName.trim()).matches())
            errors.add("Environment variable names use letters, digits and underscores.");
        boolean has = tokenGiven || (envName != null && !envName.isBlank()) || (k.gitToken != null && !k.gitToken.isBlank());
        if (!has) errors.add("A GitLab key needs a git token too (or the name of a variable that holds it).");
        return errors;
    }
}
