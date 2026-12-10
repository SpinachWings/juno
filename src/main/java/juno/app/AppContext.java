package juno.app;

import juno.model.Settings;
import juno.provider.claude.ClaudeCodeProvider;
import juno.runtime.AgentRuntime;
import juno.skills.SkillLibrary;
import juno.store.JunoHome;
import juno.store.KeyringTokenStore;
import juno.store.SettingsStore;
import juno.store.TokenStore;
import java.util.ArrayList;
import java.util.List;

/** The app's shared services and the live settings. UI code calls {@link #save()} after changing {@link #settings}. */
public final class AppContext {
    public final JunoHome home;
    public final SettingsStore store;
    public final TokenStore tokens;
    public final ClaudeCodeProvider provider;
    public final SkillLibrary skills;
    public final AgentRuntime runtime;
    public Settings settings;

    private final List<Runnable> listeners = new ArrayList<>();

    public AppContext(JunoHome home, TokenStore tokens, ClaudeCodeProvider provider) {
        this.home = home;
        this.store = new SettingsStore(home);
        this.tokens = tokens;
        this.provider = provider;
        this.skills = new SkillLibrary(home);
        this.settings = store.load();
        this.runtime = new AgentRuntime(home, provider, () -> settings, skills, tokens);
    }

    public static AppContext create() {
        JunoHome home = JunoHome.fromEnvironment();
        return new AppContext(home, new KeyringTokenStore(), new ClaudeCodeProvider());
    }

    public void save() {
        store.save(settings);
        new ArrayList<>(listeners).forEach(Runnable::run);
    }

    /** Called after every save (e.g. the toolbar re-checks the Claude Code version). */
    public void onSaved(Runnable listener) {
        listeners.add(listener);
    }

    public void offSaved(Runnable listener) {
        listeners.remove(listener);
    }
}
