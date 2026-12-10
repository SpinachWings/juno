package juno.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** A skill pack (design §5.4). Every agent but Juno gets every pack; the files live under {@code ~/.juno/skills}. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SkillPack {
    public String id;
    public String name = "";
    public boolean bundled;
}
