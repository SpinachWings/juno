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
    /** The About page was shown once, on the first start. */
    public boolean welcomed;

    public String effectiveClaudePath() {
        return claudePath == null || claudePath.isBlank() ? "claude" : claudePath.trim();
    }
}
