package juno.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

/** Everything in {@code ~/.juno/settings.json} (design §5). */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Settings {
    public int version = 3;
    /** Blank = {@code claude} on PATH. */
    public String claudePath = "";
    public List<Key> keys = new ArrayList<>();
    public List<SkillPack> skillPacks = new ArrayList<>();
    /** Folders shown in the Folders view, in order (design §9). */
    public List<String> folders = new ArrayList<>();
    /** Agent-to-agent messages in a chain before it stops without a message from the user (design §4.3). */
    public int hopLimit = 10;
    /** Minutes after which an idle agent's process is closed; its next message resumes it (design §7.6). */
    public int idleMinutes = 10;

    public static final int MAX_HOPS = 100;
    public static final int MAX_IDLE_MINUTES = 24 * 60;

    /** The hop limit, kept within 1–100 whatever the file says. */
    public int hops() {
        return Math.clamp(hopLimit, 1, MAX_HOPS);
    }

    /** The idle timeout in milliseconds, from 1 minute to a day whatever the file says. */
    public long idleMillis() {
        return Math.clamp(idleMinutes, 1, MAX_IDLE_MINUTES) * 60_000L;
    }

    public String effectiveClaudePath() {
        return claudePath == null || claudePath.isBlank() ? "claude" : claudePath.trim();
    }
}
