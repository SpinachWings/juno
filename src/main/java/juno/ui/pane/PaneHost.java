package juno.ui.pane;

import juno.model.Agent;

/** What a pane asks of the board it sits in (design §7.1): split, hide, maximise, and being used last. */
public interface PaneHost {
    /** Adds an agent next to the pane: to its right, or in a new row below it. */
    void split(String paneId, boolean right);

    /** Closing a pane hides the agent; it keeps running. */
    void hide(String paneId);

    void toggleMaximise(String paneId);

    boolean maximised(String paneId);

    /** The agent was archived from its editor. */
    void archived(Agent a);

    /** The pane was clicked or focused: "+ New agent" splits the pane used last. */
    void used(String paneId);
}
