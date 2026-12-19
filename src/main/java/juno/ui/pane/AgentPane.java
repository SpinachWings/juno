package juno.ui.pane;

import juno.app.AppContext;
import juno.model.Agent;
import juno.provider.AgentEvent;
import juno.comms.PermissionRules;
import juno.runtime.AgentRuntime;
import juno.runtime.CommandRegistry;
import juno.runtime.LiveAgent;
import juno.runtime.Meters;
import juno.runtime.Orchestration;
import juno.runtime.PaneCommands;
import juno.ui.Ui;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

/**
 * One agent's pane (design §7.2–§7.5): top bar, the output, the permission card, the "can talk to" line, the context
 * meter and the input with autocomplete. It only shows the agent; the agent's events live in the runtime.
 */
public final class AgentPane {
    /** Smallest size of a pane (design §7.1). */
    public static final double MIN_WIDTH = 320;
    public static final double MIN_HEIGHT = 220;

    private final AppContext ctx;
    private final AgentRuntime runtime;
    private final PaneCommands commands;
    private final Agent agent;
    private final PaneHost host;
    private final HBox top;
    private final Button maximise = Ui.button("⤢", this::maximise);
    private final BorderPane root = new BorderPane();
    private final OutputView output;
    private final Label status = new Label();
    private final Label unread = new Label("●");
    private final Label name = new Label();
    private final Label where = new Label();
    private final Label modelLabel = new Label();
    private final Button resume = Ui.button("⟳", this::resume);
    private final Button stop = Ui.button("■", this::stop);
    private final HBox contacts = new HBox(4);
    private final Label context = new Label();
    private final Label turnInfo = new Label();
    private final VBox cards = new VBox(6);
    private final TextArea input = new TextArea();
    private final boolean juno;
    private final List<Node> boardOnly = new ArrayList<>();
    private boolean embedded;
    private String shownPermission;
    private final AgentRuntime.Listener listener;
    /** "Show earlier" above the output, while the pane leaves out the start of the conversation (design §7.6). */
    private final Label earlierText = new Label();
    private final HBox earlier;
    /** How many events the output holds from the journal's end, and how many come before them. */
    private int loaded;
    private int hidden;

    public AgentPane(AppContext ctx, Agent agent, PaneHost host) {
        this.ctx = ctx;
        this.host = host;
        this.runtime = ctx.runtime;
        this.commands = new PaneCommands(runtime);
        this.agent = agent;
        this.juno = Orchestration.isJuno(agent);
        this.output = new OutputView(() -> runtime.folders(agent).get(0).toString());

        unread.getStyleClass().add("unread-dot");
        name.getStyleClass().add("pane-name");
        where.getStyleClass().add("dim");
        modelLabel.getStyleClass().add("dim");
        status.getStyleClass().add("status-chip");
        where.setMinWidth(0);
        modelLabel.setMinWidth(0);
        name.setMinWidth(Region.USE_PREF_SIZE);
        status.setMinWidth(Region.USE_PREF_SIZE);
        // ⟳ and ■ are often disabled, and JavaFX shows no tooltip on a disabled control: the tip sits on a holder.
        Node resumeHolder = tipHolder(resume, "Resume (/resume): continue after an interruption or a failure, with a "
                + "recap of what was done. Available when the agent is Interrupted or Failed.");
        Node stopHolder = tipHolder(stop, "Stop (/stop): interrupt the current turn; the conversation is kept. "
                + "Available while the agent is working.");
        Button edit = Ui.button("⋯", this::edit);
        Ui.withTip(edit, editTip(agent));
        Button right = Ui.button("⇥", () -> host.split(agent.id, true));
        Ui.withTip(right, "Add an agent to the right of this pane, in this row (a new one, or one you hid)");
        Button down = Ui.button("⤓", () -> host.split(agent.id, false));
        Ui.withTip(down, "Add an agent in a new row below this one (a new one, or one you hid)");
        Button hide = Ui.button("✕", () -> host.hide(agent.id));
        Ui.withTip(hide, "Hide this pane. " + agent.name + " keeps running; show it again from the agent list.");
        Ui.withTip(maximise, "Maximise: this pane fills the whole board for a while, the others stay where they "
                + "were. Click again, double-click the bar or press Esc to put the board back.");
        top = new HBox(6, status, unread, name, where, Ui.grow(), modelLabel, resumeHolder, stopHolder, right, down,
                maximise, hide, edit);
        boardOnly.addAll(List.of(right, down, maximise, hide));
        top.setAlignment(Pos.CENTER_LEFT);
        top.getStyleClass().add("pane-top");
        top.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && !embedded && e.getTarget() instanceof Node n && !isButton(n)) maximise();
        });

        contacts.setAlignment(Pos.CENTER_LEFT);
        contacts.setMinWidth(Region.USE_PREF_SIZE); // the turn info shrinks first
        context.getStyleClass().add("meter-text");
        turnInfo.getStyleClass().add("dim");
        turnInfo.setMinWidth(0);
        HBox meters = new HBox(14, contacts, Ui.grow(), turnInfo, context);
        meters.setAlignment(Pos.CENTER_LEFT);
        meters.getStyleClass().add("pane-meters");

        earlierText.getStyleClass().add("dim");
        earlierText.setMinWidth(0);
        Button showEarlier = Ui.button("Show earlier", this::showEarlier);
        Ui.withTip(showEarlier, "Load " + AgentRuntime.WINDOW + " more events of this conversation from its journal "
                + "(past a /clear too). Long conversations load only their end, to keep Juno light.");
        earlier = new HBox(8, earlierText, Ui.grow(), showEarlier);
        earlier.setAlignment(Pos.CENTER_LEFT);
        earlier.getStyleClass().add("pane-earlier");
        earlier.managedProperty().bind(earlier.visibleProperty());
        earlier.setVisible(false);

        input.setPromptText("Message " + agent.name + " — / for commands");
        input.setWrapText(true);
        input.setPrefRowCount(3);
        input.getStyleClass().add("pane-input");
        Autocomplete ac = new Autocomplete(input, this::suggestions, this::submit);
        input.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.isConsumed() || e.getCode() != KeyCode.ENTER || ac.showing()) return;
            e.consume();
            // Shift+Enter: a new line (JavaFX's text area only maps a plain Enter to one). Enter: send.
            if (e.isShiftDown()) input.replaceSelection("\n");
            else submit();
        });
        input.focusedProperty().addListener((o, a, b) -> { if (b) runtime.markRead(agent); });
        output.onUserScroll(() -> runtime.markRead(agent));
        output.node().setOnMousePressed(e -> runtime.markRead(agent));

        // The permission card scrolls once it would take more than half the pane.
        javafx.scene.control.ScrollPane cardScroll = new javafx.scene.control.ScrollPane(cards);
        cardScroll.setFitToWidth(true);
        cardScroll.setHbarPolicy(javafx.scene.control.ScrollPane.ScrollBarPolicy.NEVER);
        cardScroll.getStyleClass().add("cards-scroll");
        cardScroll.prefViewportHeightProperty().bind(javafx.beans.binding.Bindings.min(cards.heightProperty(),
                root.heightProperty().multiply(0.5)));
        cardScroll.visibleProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(cards.getChildren()));
        cardScroll.managedProperty().bind(cardScroll.visibleProperty());
        VBox bottom = new VBox(6, cardScroll, meters, input);
        bottom.getStyleClass().add("pane-bottom");
        root.setTop(top);
        StackPane outputHolder = new StackPane(output.node());
        VBox.setVgrow(outputHolder, Priority.ALWAYS);
        root.setCenter(new VBox(earlier, outputHolder));
        root.setBottom(bottom);
        root.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> host.used(agent.id));
        root.setMinSize(MIN_WIDTH, MIN_HEIGHT);
        root.getStyleClass().add("agent-pane");

        LiveAgent l = runtime.live(agent.id);
        if (l != null) show(l.view());
        listener = new AgentRuntime.Listener() {
            @Override public void changed(Agent a) { if (a == agent) Platform.runLater(AgentPane.this::refresh); }

            @Override public void event(Agent a, AgentEvent e) {
                if (a == agent) Platform.runLater(() -> {
                    output.add(e);
                    loaded++;
                    refresh();
                });
            }

            @Override public void agentsChanged() {
                Platform.runLater(AgentPane.this::refresh);
            }

            @Override public void conversationChanged(Agent a) {
                if (a != agent) return;
                LiveAgent now = runtime.live(agent.id);
                if (now == null) return;
                // The new conversation as it is now; events after this arrive through event() in order.
                juno.runtime.Journal.Tail view = now.view();
                Platform.runLater(() -> {
                    show(view);
                    refresh();
                });
            }
        };
        runtime.addListener(listener);
        refresh();
    }

    /** The tooltip of ⋯, on a pane and in the Agents list. */
    public static String editTip(Agent a) {
        return Orchestration.isJuno(a) ? "Juno's settings: colour, model, effort and the rules you always allowed"
                : "Settings: name, colour, folders, model, effort, keys, the rules you always allowed, and Archive";
    }

    /** The pane is gone for good (its agent was archived): it stops listening to the runtime. */
    public void dispose() {
        runtime.removeListener(listener);
    }

    public BorderPane root() {
        return root;
    }

    /** The bar that is dragged to swap panes and double-clicked to maximise. */
    public HBox topBar() {
        return top;
    }

    private static boolean isButton(Node n) {
        for (Node x = n; x != null; x = x.getParent()) {
            if (x instanceof Button || x.getStyleClass().contains("tip-holder")) return true;
        }
        return false;
    }

    /** A button inside a holder that carries its tooltip, so the tip shows even while the button is disabled. */
    private static Node tipHolder(Button b, String tip) {
        StackPane holder = new StackPane(b);
        holder.getStyleClass().add("tip-holder");
        Tooltip t = new Tooltip(tip);
        t.setWrapText(true);
        t.setMaxWidth(380);
        Tooltip.install(holder, t);
        return holder;
    }

    private void maximise() {
        host.toggleMaximise(agent.id);
    }

    /** Re-reads the agent's state into the bar (e.g. after the board changed which pane is maximised). */
    public void refreshNow() {
        refresh();
    }

    /** Shown beside the files instead of on the board (design §9): without the buttons that arrange the board. */
    public void setEmbedded(boolean embedded) {
        this.embedded = embedded;
        for (Node n : boardOnly) {
            n.setVisible(!embedded);
            n.setManaged(!embedded);
        }
    }

    public Agent agent() {
        return agent;
    }

    public void focusInput() {
        input.requestFocus();
    }

    private void edit() {
        AgentEditor.edit(ctx, root.getScene() == null ? null : root.getScene().getWindow(), agent, () -> host.archived(agent));
    }

    // ------------------------------------------------------------------ state → view

    private void refresh() {
        LiveAgent l = runtime.live(agent.id);
        if (l == null) return; // archived; the board drops the pane
        status.setText(agent.statusText());
        status.getStyleClass().removeAll("good", "warn", "bad", "done");
        switch (agent.status) {
            case WORKING -> status.getStyleClass().add("good");
            case DONE -> status.getStyleClass().add("done");
            case PERMISSION -> status.getStyleClass().add("warn");
            case FAILED, INTERRUPTED -> status.getStyleClass().add("bad");
            default -> { }
        }
        tip(status, agent.statusDetail);
        unread.setVisible(agent.unread);
        name.setText(agent.name);
        input.setPromptText("Message " + agent.name + " — / for commands");
        where.setText(whereText());
        // Agents' folders and branches are listed by /worktreesandbranches: one label couldn't say which folder a
        // branch belonged to. Juno's pane still says what she is.
        where.setVisible(juno);
        where.setManaged(juno);
        tip(where, String.join("\n", agent.folders));
        maximise.setText(host.maximised(agent.id) ? "⤡" : "⤢");
        modelLabel.setText((agent.model.isBlank() ? "default model" : agent.model)
                + (agent.effort.isBlank() ? "" : " · " + agent.effort));
        resume.setDisable(agent.turnOpen || (agent.status != Agent.Status.INTERRUPTED && agent.status != Agent.Status.FAILED));
        stop.setDisable(!agent.turnOpen);
        root.setStyle("-fx-border-color: " + agent.colour + ";");
        refreshContacts();

        int pct = Meters.percent(l.contextTokens, l.contextWindow);
        context.setText("ctx " + Meters.context(l.contextTokens, l.contextWindow));
        context.getStyleClass().removeAll("warn", "bad");
        if (l.contextWindow > 0 && pct >= 90) context.getStyleClass().add("bad");
        else if (l.contextWindow > 0 && pct >= 70) context.getStyleClass().add("warn");
        tip(context, "Last call — input " + l.lastInput + " · output " + l.lastOutput + " · cache read "
                + l.lastCacheRead + " · cache write " + l.lastCacheWrite);
        turnInfo.setText("last turn " + Meters.tokens(l.lastTurnTokens) + " · conversation "
                + Meters.tokens(l.conversationTokens) + " · " + Meters.usd(l.conversationCost) + " API-price estimate");
        refreshCards(l);
    }

    /** "juno · main" for the first folder and its branch; "+2" for further folders; "no folder" without one. */
    private String whereText() {
        if (juno) return "orchestrator";
        if (agent.folders.isEmpty()) return "no folder";
        Path first = Path.of(agent.folders.get(0));
        String s = first.getFileName() == null ? first.toString() : first.getFileName().toString();
        if (agent.folders.size() > 1) s += " +" + (agent.folders.size() - 1);
        if (!agent.branch.isBlank()) s += " · " + agent.branch;
        return s;
    }

    /** "can talk to" with each name in its colour (design §4.1); Juno talks to everyone. */
    private void refreshContacts() {
        Label lead = Ui.dim("can talk to:");
        lead.setMinWidth(Region.USE_PREF_SIZE);
        contacts.getChildren().setAll(lead);
        if (juno) {
            Label all = Ui.dim("everyone");
            all.setMinWidth(Region.USE_PREF_SIZE);
            contacts.getChildren().add(all);
            return;
        }
        List<Agent> who = runtime.orchestration().contacts(agent);
        for (int i = 0; i < who.size(); i++) {
            Agent x = who.get(i);
            Label n = new Label(x.name + (i < who.size() - 1 ? "," : ""));
            n.setStyle("-fx-text-fill: " + x.colour + ";");
            n.setMinWidth(Region.USE_PREF_SIZE);
            tip(n, x.statusText());
            contacts.getChildren().add(n);
        }
    }

    /** One tooltip per label, updated in place. */
    private static void tip(Label l, String text) {
        if (text == null || text.isBlank()) {
            l.setTooltip(null);
            return;
        }
        if (l.getTooltip() == null) {
            Tooltip t = new Tooltip();
            t.setWrapText(true);
            t.setMaxWidth(420);
            l.setTooltip(t);
        }
        l.getTooltip().setText(text);
    }

    private void refreshCards(LiveAgent l) {
        List<LiveAgent.PendingPermission> perms = new ArrayList<>(l.pendingPermissions());
        perms.sort(java.util.Comparator.comparing(p -> !p.question())); // a question first: the agent is stopped on it
        String permId = perms.isEmpty() ? null : perms.get(0).id;
        if (java.util.Objects.equals(permId, shownPermission)) return;
        shownPermission = permId;
        cards.getChildren().clear();
        if (permId != null) {
            LiveAgent.PendingPermission pp = perms.get(0);
            cards.getChildren().add(pp.question() ? questionCard(pp) : permissionCard(pp));
        }
    }

    /**
     * An AskUserQuestion as Claude's own apps show it (design §7.4): each question with its choices (one, or several
     * when it allows), a field for an answer of your own, Answer and Skip. The agent waits until then.
     */
    private VBox questionCard(LiveAgent.PendingPermission pp) {
        Label title = new Label("❓ " + agent.name + " asks you to decide");
        title.getStyleClass().add("card-title");
        VBox card = new VBox(8, title);
        List<java.util.function.Supplier<String>> picks = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        Button send = Ui.primary("Answer", () -> { });
        Runnable check = () -> send.setDisable(picks.stream().anyMatch(s -> s.get().isBlank()));
        for (var q : pp.input.path("questions")) {
            String text = q.path("question").asText();
            texts.add(text);
            boolean multi = q.path("multiSelect").asBoolean(false);
            Label head = Ui.dim(q.path("header").asText("") + (multi ? "  ·  choose any" : ""));
            Label question = new Label(text);
            question.setWrapText(true);
            question.getStyleClass().add("question-text");
            javafx.scene.layout.FlowPane options = new javafx.scene.layout.FlowPane(6, 6);
            javafx.scene.control.ToggleGroup group = multi ? null : new javafx.scene.control.ToggleGroup();
            List<javafx.scene.control.ToggleButton> buttons = new ArrayList<>();
            TextField own = new TextField();
            own.setPromptText("Or type your own answer");
            for (var o : q.path("options")) {
                javafx.scene.control.ToggleButton b = new javafx.scene.control.ToggleButton(o.path("label").asText());
                b.getStyleClass().add("question-option");
                String desc = o.path("description").asText("");
                if (!desc.isBlank()) Ui.withTip(b, desc);
                if (group != null) b.setToggleGroup(group);
                b.selectedProperty().addListener((obs, was, is) -> {
                    if (is) own.clear();
                    check.run();
                });
                buttons.add(b);
                options.getChildren().add(b);
            }
            own.textProperty().addListener((obs, was, is) -> {
                if (!is.isBlank()) buttons.forEach(b -> b.setSelected(false));
                check.run();
            });
            own.setOnAction(e -> { if (!send.isDisable()) send.fire(); });
            picks.add(() -> {
                if (!own.getText().isBlank()) return own.getText().strip();
                return String.join(", ", buttons.stream().filter(javafx.scene.control.ToggleButton::isSelected)
                        .map(javafx.scene.control.ToggleButton::getText).toList());
            });
            card.getChildren().add(new VBox(4, head, question, options, own));
        }
        send.setOnAction(e -> {
            java.util.Map<String, String> answers = new java.util.LinkedHashMap<>();
            for (int i = 0; i < texts.size(); i++) answers.put(texts.get(i), picks.get(i).get());
            questionAnswered(pp, answers);
        });
        check.run();
        Button skip = Ui.button("Skip", () -> questionAnswered(pp, null));
        Ui.withTip(skip, "Don't choose: " + agent.name + " is told you skipped it and carries on with its own judgement.");
        card.getChildren().add(new HBox(8, send, Ui.grow(), skip));
        card.getStyleClass().addAll("card-permission", "card-question");
        return card;
    }

    private void questionAnswered(LiveAgent.PendingPermission pp, java.util.Map<String, String> answers) {
        String err = runtime.answerQuestion(agent, pp.id, answers);
        if (err != null) runtime.say(agent, err, "warn");
        input.requestFocus();
    }

    /** Allow once, always allow (with the rule editable first), or deny (design §7.4). */
    private VBox permissionCard(LiveAgent.PendingPermission pp) {
        Label title = new Label("🔐 " + agent.name + " wants " + pp.tool + ": " + permissionDetail(pp));
        title.setWrapText(true);
        title.setMaxHeight(96); // the rest is an ellipsis with the whole text in a tooltip
        title.getStyleClass().add("card-title");
        TextField rule = new TextField(pp.proposedRule);
        rule.getStyleClass().add("mono");
        HBox.setHgrow(rule, Priority.ALWAYS);
        Label desc = Ui.dim("= " + pp.proposedDescription);
        rule.textProperty().addListener((o, a, b) -> desc.setText(
                PermissionRules.validAll(b) ? "= " + PermissionRules.describeAll(b) : "not a valid rule"));
        Button once = Ui.primary("Allow once", () -> answer(pp, AgentRuntime.Answer.ALLOW_ONCE, null));
        Button always = Ui.button("Always allow for " + agent.name, () -> answer(pp, AgentRuntime.Answer.ALLOW_AGENT, rule.getText()));
        Button deny = Ui.button("Deny", () -> answer(pp, AgentRuntime.Answer.DENY, null));
        deny.getStyleClass().add("danger");
        HBox buttons = new HBox(8, once, always, Ui.grow(), deny);
        HBox ruleRow = new HBox(8, Ui.dim("Rule:"), rule);
        ruleRow.setAlignment(Pos.CENTER_LEFT);
        VBox card = new VBox(6, title, ruleRow, desc, buttons);
        card.getStyleClass().add("card-permission");
        return card;
    }

    private static String permissionDetail(LiveAgent.PendingPermission pp) {
        var in = pp.input;
        return switch (pp.tool) {
            case "Bash" -> in.path("command").asText();
            case "Edit", "Write", "MultiEdit", "Read" -> in.path("file_path").asText();
            case "WebFetch" -> in.path("url").asText();
            default -> in.toString();
        };
    }

    private void answer(LiveAgent.PendingPermission pp, AgentRuntime.Answer a, String rule) {
        String err = runtime.answer(agent, pp.id, a, rule);
        if (err != null) runtime.say(agent, err, "warn");
        input.requestFocus();
    }

    // ------------------------------------------------------------------ input

    /** Types {@code text} and presses Enter (also used by the screenshot tools). */
    public void submit(String text) {
        input.setText(text);
        submit();
    }

    private void submit() {
        String text = input.getText();
        if (text.isBlank()) return;
        switch (commands.handle(agent, text)) {
            case PaneCommands.Outcome.Sent s -> { }
            case PaneCommands.Outcome.Said s -> { if (!s.text().isEmpty()) runtime.say(agent, s.text(), s.level()); }
            case PaneCommands.Outcome.Help h -> runtime.say(agent, help(h.commands()), "info");
            case PaneCommands.Outcome.Conversations c -> {
                input.clear();
                ConversationsWindow.show(runtime, agent, root.getScene() == null ? null : root.getScene().getWindow());
                return;
            }
        }
        input.clear();
        runtime.markRead(agent);
    }

    private static String help(List<CommandRegistry.Command> cmds) {
        StringBuilder sb = new StringBuilder("Juno's commands here:\n");
        int w = cmds.stream().mapToInt(c -> c.usage().length()).max().orElse(10);
        for (CommandRegistry.Command c : cmds) {
            sb.append("  ").append(c.usage()).append(" ".repeat(w - c.usage().length() + 2)).append(c.description()).append('\n');
        }
        sb.append("Anything else, including Claude Code's own /commands and skills, goes to the agent.");
        return sb.toString();
    }

    private List<Autocomplete.Item> suggestions(String typed) {
        String lower = typed.toLowerCase(Locale.ROOT);
        List<String> names = runtime.agents().stream().map(a -> a.name).filter(n -> !n.equals(agent.name)).toList();
        for (String c : List.of("cantalkto", "stoptalkingto", "assign", "report")) {
            if (lower.startsWith("/" + c + " ") && !lower.matches("/" + c + "\\s+\\S+\\s.*")) {
                List<String> choices = new ArrayList<>(names);
                if (c.equals("report")) choices.add("all");
                return Autocomplete.after(typed, "/" + c + " ", choices, c.equals("assign") ? " " : "",
                        n -> runtime.byName(n).map(Agent::statusText).orElse(""));
            }
        }
        if (lower.startsWith("/activate ") && !lower.matches("/activate\\s+\\S+\\s.*")) {
            return Autocomplete.after(typed, "/activate ", runtime.activateChoices(agent), "", s -> "skill");
        }
        if (typed.contains(" ")) return List.of();
        // Joined to the command (/cantalktobob, /activatesuperpowers): the same choices, without the space.
        for (String c : List.of("stoptalkingto", "cantalkto", "activate", "assign", "report")) {
            if (!lower.startsWith("/" + c) || lower.length() == c.length() + 1) continue;
            if (c.equals("activate")) {
                return Autocomplete.after(typed, typed.substring(0, c.length() + 1), runtime.activateChoices(agent), "",
                        s -> "skill");
            }
            List<String> choices = new ArrayList<>(names);
            if (c.equals("report")) choices.add("all");
            List<Autocomplete.Item> joined = Autocomplete.after(typed, typed.substring(0, c.length() + 1), choices,
                    c.equals("assign") ? " " : "", n -> runtime.byName(n).map(Agent::statusText).orElse(""));
            if (!joined.isEmpty()) return joined;
        }
        List<Autocomplete.Item> out = new ArrayList<>();
        String q = lower.substring(1);
        for (CommandRegistry.Command c : commands.available(agent)) {
            if (!c.name().startsWith(q)) continue;
            boolean takesArgs = c.usage().contains("<");
            out.add(new Autocomplete.Item("/" + c.name() + (takesArgs ? " " : ""), c.usage(), c.description()));
        }
        return out;
    }

    /** Replaces the output with {@code view}: the end of the conversation, and how many events come before it. */
    private void show(juno.runtime.Journal.Tail view) {
        output.clear();
        output.addAll(view.events());
        loaded = view.events().size();
        hidden = view.hidden();
        earlierText.setText(hidden == 1 ? "1 earlier event isn't shown." : hidden + " earlier events aren't shown.");
        earlier.setVisible(hidden > 0);
    }

    /** "Show earlier": the output again with {@link AgentRuntime#WINDOW} more events before what it shows. */
    private void showEarlier() {
        show(runtime.earlier(agent, loaded + AgentRuntime.WINDOW));
    }

    private void resume() {
        String err = runtime.resume(agent);
        if (err != null) runtime.say(agent, err, "warn");
    }

    private void stop() {
        String err = runtime.stop(agent);
        if (err != null) runtime.say(agent, err, "warn");
    }
}
