package juno;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Stands in for {@code claude auth login} / {@code logout}: prints a link and Claude Code's prompt (no newline after
 * it), reads the pasted code; {@code good-code} signs in (exit 0), anything else fails (exit 1).
 */
public final class FakeLogin {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("logout")) {
            System.out.println("Successfully logged out from your Anthropic account.");
            return;
        }
        System.out.println("Opening browser to sign in…");
        System.out.println("If the browser didn't open, visit: https://example.test/oauth/authorize?code=true");
        System.out.print("Paste code here if prompted > ");
        System.out.flush();
        String code = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
        if ("good-code".equals(code)) {
            System.out.println("Login successful.");
        } else {
            System.out.println("OAuth error: Invalid code.");
            System.exit(1);
        }
    }
}
