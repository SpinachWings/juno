package juno.ui.settings;

import juno.app.AppContext;
import juno.model.SkillPack;
import juno.ui.Ui;
import java.io.File;
import java.io.IOException;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.FileChooser;

/**
 * Settings → Skills (design §5.4): the skill packs every agent but Juno gets. Import a pack, or remove one you imported;
 * changes save at once and reach each agent with its next message.
 */
public final class SkillsTab extends BorderPane {
    private static final String LOCK = "🔒";

    private final AppContext ctx;
    private final ListView<SkillPack> list = new ListView<>();
    private final VBox detail = new VBox(10);
    private final Label message = Ui.dim("");

    public SkillsTab(AppContext ctx) {
        this.ctx = ctx;
        setPadding(new Insets(12));

        list.getStyleClass().add("side-list");
        list.setPrefWidth(220);
        list.setCellFactory(v -> new ListCell<>() {
            { Ui.fit(this); }
            @Override protected void updateItem(SkillPack p, boolean empty) {
                super.updateItem(p, empty);
                setText(empty || p == null ? null : (p.bundled ? LOCK + " " : "   ") + p.name);
            }
        });
        list.getSelectionModel().selectedItemProperty().addListener((o, a, p) -> show(p));
        Button importFile = Ui.button("Import file…", this::importFile);
        VBox left = new VBox(8, importFile, list);
        VBox.setVgrow(list, Priority.ALWAYS);
        left.setPadding(new Insets(0, 12, 0, 0));
        setLeft(left);

        detail.setPadding(new Insets(0, 4, 12, 4));
        ScrollPane sp = new ScrollPane(detail);
        sp.setFitToWidth(true);
        setCenter(sp);
        reload(null);
    }

    private void reload(String selectId) {
        list.setItems(FXCollections.observableArrayList(ctx.settings.skillPacks));
        SkillPack sel = ctx.settings.skillPacks.stream().filter(p -> p.id.equals(selectId)).findFirst()
                .orElse(ctx.settings.skillPacks.isEmpty() ? null : ctx.settings.skillPacks.get(0));
        if (sel != null) list.getSelectionModel().select(sel);
        else show(null);
    }

    private void changed() {
        ctx.save();
    }

    private void importFile() {
        FileChooser fc = new FileChooser();
        fc.setTitle("Import skills");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Skill files", "*.md", "*.zip", "*.skill"));
        File f = fc.showOpenDialog(getScene().getWindow());
        if (f != null) importFrom(f);
    }

    private void importFrom(File f) {
        try {
            SkillPack pack = ctx.skills.importPack(f.toPath(), ctx.settings);
            changed();
            reload(pack.id);
            message.setText("Imported “" + pack.name + "” with " + ctx.skills.skillsOf(pack).size() + " skill(s).");
        } catch (IOException | RuntimeException e) {
            Ui.error(getScene().getWindow(), "Couldn't import", e.getMessage());
        }
    }

    private void show(SkillPack pack) {
        detail.getChildren().clear();
        if (pack == null) {
            detail.getChildren().addAll(Ui.dim("Import a SKILL.md, or a .zip / .skill file."), message);
            return;
        }
        detail.getChildren().add(Ui.heading(pack.name));
        detail.getChildren().add(Ui.dim(pack.bundled
                ? LOCK + " Bundled with Juno, refreshed from Juno's copy on start-up. Every agent but Juno has it."
                : "Every agent but Juno has it, from its next message."));
        VBox names = new VBox(4);
        for (String skill : ctx.skills.skillsOf(pack)) names.getChildren().add(new Label(pack.id + ":" + skill));
        detail.getChildren().addAll(Ui.subheading("Skills"), names);

        if (!pack.bundled) {
            detail.getChildren().add(Ui.button("Remove pack", () -> {
                if (!Ui.confirm(getScene().getWindow(), "Remove pack",
                        "Remove “" + pack.name + "” from the library?", "Remove")) return;
                try {
                    ctx.skills.remove(pack, ctx.settings);
                    changed();
                    reload(null);
                } catch (IOException e) {
                    Ui.error(getScene().getWindow(), "Couldn't remove", e.getMessage());
                }
            }));
        }
        detail.getChildren().add(message);
    }
}
