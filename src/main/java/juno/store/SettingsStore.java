package juno.store;

import juno.model.Settings;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.UUID;

/** Loads and saves {@code settings.json}. */
public final class SettingsStore {
    private final JunoHome home;

    public SettingsStore(JunoHome home) {
        this.home = home;
    }

    public Settings load() {
        Settings s;
        try {
            s = Files.exists(home.settingsFile())
                    ? Json.MAPPER.readValue(home.settingsFile().toFile(), Settings.class)
                    : new Settings();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + home.settingsFile() + ": " + e.getMessage(), e);
        }
        normalise(s);
        return s;
    }

    public void save(Settings s) {
        normalise(s);
        try {
            AtomicFiles.write(home.settingsFile(), Json.MAPPER.writeValueAsBytes(s));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + home.settingsFile() + ": " + e.getMessage(), e);
        }
    }

    public static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** Fills missing ids. */
    static void normalise(Settings s) {
        s.keys.forEach(k -> { if (k.id == null || k.id.isBlank()) k.id = newId(); });
    }
}
