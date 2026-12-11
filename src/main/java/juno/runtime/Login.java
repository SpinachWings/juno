package juno.runtime;

import juno.model.Agent;
import juno.provider.Provider;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

/**
 * {@code /login} (design §8): signs Claude Code in from a pane, for every agent at once (they share its config folder).
 * Runs the provider's login command with the agents' environment; its output shows in the pane it was started from,
 * and while it runs, what is typed there goes to its input (the code the browser shows), never into the output or a
 * journal. One at a time.
 */
final class Login {
    private final AgentRuntime rt;
    private final Provider provider;
    private final Supplier<String> executable;
    private Process process;
    private Agent pane;

    Login(AgentRuntime rt, Provider provider, Supplier<String> executable) {
        this.rt = rt;
        this.provider = provider;
        this.executable = executable;
    }

    /** Whether a login is running in {@code a}'s pane (so what is typed there is for it). */
    synchronized boolean runningIn(Agent a) {
        return process != null && process.isAlive() && pane != null && pane.id.equals(a.id);
    }

    /** Starts the login in {@code a}'s pane; an error to show, or null. (Messages go out after the lock is let go.) */
    String start(Agent a) {
        Process p;
        synchronized (this) {
            if (process != null && process.isAlive()) {
                return "A login is already running in " + pane.name + "'s pane: paste the code there, or /stop it there.";
            }
            List<String> cmd = provider.loginCommand(executable.get());
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true)
                    .directory(new java.io.File(System.getProperty("user.home")));
            provider.cleanEnvironment(pb.environment());
            try {
                process = pb.start();
            } catch (IOException e) {
                process = null;
                return "Couldn't start " + String.join(" ", cmd) + ": " + e.getMessage();
            }
            pane = a;
            p = process;
        }
        rt.say(a, "Signing Claude Code in (for every agent; config folder: " + provider.configFolder() + "). A browser "
                + "page opens; if it shows a code, paste it here and press Enter. /stop cancels.", "info");
        Thread reader = new Thread(() -> read(p, a), "juno-login");
        reader.setDaemon(true);
        reader.start();
        return null;
    }

    /** Sends what was typed (the code) to the login's input; it is not shown or kept. */
    void input(String text) {
        Process p;
        Agent a;
        synchronized (this) {
            p = process;
            a = pane;
        }
        if (p == null || !p.isAlive()) return;
        try {
            OutputStream in = p.getOutputStream();
            in.write((text.strip() + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
            in.flush();
            rt.say(a, "Code sent to Claude Code.", "info");
        } catch (IOException e) {
            rt.say(a, "Couldn't send the code: " + e.getMessage(), "bad");
        }
    }

    /** {@code /stop} in the pane while it runs, or Juno closing. */
    void cancel() {
        Process p;
        Agent a;
        synchronized (this) {
            p = process;
            a = pane;
            process = null;
        }
        if (p != null && p.isAlive()) {
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
            if (a != null) rt.say(a, "Login cancelled.", "warn");
        }
    }

    /** {@code /logout}: signs Claude Code out (every agent). The message to show. */
    String logout() {
        try {
            ProcessBuilder pb = new ProcessBuilder(provider.logoutCommand(executable.get())).redirectErrorStream(true);
            provider.cleanEnvironment(pb.environment());
            Process p = pb.start();
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            p.waitFor();
            return p.exitValue() == 0 ? "Signed Claude Code out; agents can't work until you /login again."
                    : "Couldn't sign out: " + (out.isEmpty() ? "exit " + p.exitValue() : AgentPrompts.oneLine(out));
        } catch (IOException e) {
            return "Couldn't sign out: " + e.getMessage();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Couldn't sign out: interrupted.";
        }
    }

    /**
     * Shows the login's output line by line. Its prompt ({@code Paste code here if prompted >}) ends without a newline,
     * so text ending in {@code >} shows at once too.
     */
    private void read(Process p, Agent a) {
        StringBuilder line = new StringBuilder();
        try (InputStream out = p.getInputStream()) {
            java.io.Reader r = new java.io.InputStreamReader(out, StandardCharsets.UTF_8);
            int c;
            while ((c = r.read()) != -1) {
                if (c == '\r') continue;
                if (c == '\n') {
                    show(a, line);
                } else {
                    line.append((char) c);
                    if (line.toString().stripTrailing().endsWith(">")) show(a, line);
                }
            }
            show(a, line);
            int code = p.waitFor();
            synchronized (this) {
                if (process != p) return; // cancelled
                process = null;
            }
            if (code == 0) {
                Provider.AuthStatus s = provider.authStatus(executable.get());
                rt.say(a, "Signed in" + (s.who().isBlank() ? "" : " as " + s.who()) + ". /resume carries on with an "
                        + "agent that failed for want of it.", "good");
            } else {
                rt.say(a, "The login didn't finish (exit " + code + "). /login tries again.", "bad");
            }
        } catch (IOException e) {
            synchronized (this) { if (process == p) process = null; }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void show(Agent a, StringBuilder line) {
        String s = line.toString().strip();
        line.setLength(0);
        if (!s.isEmpty()) rt.say(a, s, "info");
    }
}
