package software.coley.recaf.ui.pane;

import atlantafx.base.theme.Styles;
import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import javafx.css.PseudoClass;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tooltip;
import javafx.scene.input.DragEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.kordamp.ikonli.carbonicons.CarbonIcons;
import software.coley.recaf.RecafBuildConfig;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.path.PathNodes;
import software.coley.recaf.services.navigation.Actions;
import software.coley.recaf.services.navigation.Navigable;
import software.coley.recaf.services.tutorial.TutorialWorkspaceBuilder;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.ui.WorkspaceOpenActions;
import software.coley.recaf.ui.config.KeybindingConfig;
import software.coley.recaf.ui.config.RecentFilesConfig;
import software.coley.recaf.ui.control.ActionButton;
import software.coley.recaf.ui.control.BoundHyperlink;
import software.coley.recaf.ui.control.BoundLabel;
import software.coley.recaf.ui.control.FontIconView;
import software.coley.recaf.ui.dnd.DragAndDrop;
import software.coley.recaf.ui.dnd.FileDropListener;
import software.coley.recaf.util.Icons;
import software.coley.recaf.util.io.IOUtil;
import software.coley.recaf.util.threading.ThreadUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;

import static software.coley.recaf.util.Lang.getBinding;

/**
 * Start screen displayed when no workspace is open.
 *
 * @author Matt Coley
 */
@Dependent
public class WelcomePane extends BorderPane implements Navigable {
	private static final PseudoClass DRAG_OVER = PseudoClass.getPseudoClass("drag-over");
	private static final int MAX_RECENT_ENTRIES = 5;

	@Inject
	public WelcomePane(@Nonnull RecentFilesConfig recentFiles,
	                   @Nonnull WorkspaceOpenActions openActions,
	                   @Nonnull WorkspaceManager workspaceManager,
	                   @Nonnull TutorialWorkspaceBuilder tutorialWorkspaceBuilder,
	                   @Nonnull Actions actions,
	                   @Nonnull KeybindingConfig keybindings) {
		Label title = new Label("Recaf");
		title.getStyleClass().add("welcome-title");
		Label version = new Label(RecafBuildConfig.VERSION);
		version.getStyleClass().add("welcome-version");
		HBox brand = new HBox(12, Icons.getIconView(Icons.LOGO, 40), new VBox(title, version));
		brand.setAlignment(Pos.CENTER_LEFT);

		Label openTitle = new BoundLabel(getBinding("menu.file.openworkspace"));
		openTitle.getStyleClass().add("welcome-open-title");
		openTitle.setWrapText(true);
		Label description = new BoundLabel(getBinding("welcome.open.description"));
		description.setWrapText(true);
		description.setMinHeight(Region.USE_PREF_SIZE);

		ActionButton openFile = new ActionButton(CarbonIcons.DOCUMENT_ADD, getBinding("menu.file.openfile"), openActions::openFile);
		openFile.getStyleClass().add(Styles.ACCENT);
		ActionButton openFolder = new ActionButton(CarbonIcons.FOLDER_ADD, getBinding("menu.file.openfolder"), openActions::openFolder);
		ActionButton openBuilder = new ActionButton(CarbonIcons.WORKSPACE_IMPORT, getBinding("menu.file.openwithlibraries"), openActions::openBuilder);
		openBuilder.getStyleClass().add(Styles.FLAT);
		FlowPane importButtons = new FlowPane(8, 8, openFile, openFolder, openBuilder);
		importButtons.disableProperty().bind(openActions.loadingProperty());

		Label dropHint = new BoundLabel(getBinding("welcome.open.drop"));
		dropHint.getStyleClass().add("welcome-secondary");
		dropHint.setWrapText(true);
		dropHint.visibleProperty().bind(openActions.loadingProperty().not());

		ProgressIndicator spinner = new ProgressIndicator();
		spinner.setPrefSize(16, 16);
		spinner.setMaxSize(16, 16);
		Label loadingLabel = new BoundLabel(getBinding("welcome.open.loading"));
		loadingLabel.setLabelFor(spinner);
		HBox loading = new HBox(8, spinner, loadingLabel);
		loading.setAlignment(Pos.CENTER_LEFT);
		spinner.progressProperty().bind(openActions.loadingProperty().map(busy -> busy ? ProgressIndicator.INDETERMINATE_PROGRESS : 0.0));
		loading.visibleProperty().bind(openActions.loadingProperty());
		StackPane status = new StackPane(dropHint, loading);
		status.setAlignment(Pos.CENTER_LEFT);

		VBox importPane = new VBox(9, openTitle, description, importButtons, status);
		importPane.getStyleClass().add("welcome-import");

		DragAndDrop.installFileSupport(this, new FileDropListener() {
			@Override
			public void onDragEnter(@Nonnull Region region, @Nonnull DragEvent event) {
				importPane.pseudoClassStateChanged(DRAG_OVER, event.getDragboard().hasFiles() && !openActions.loadingProperty().get());
			}

			@Override
			public void onDragExit(@Nonnull Region region, @Nonnull DragEvent event) {
				importPane.pseudoClassStateChanged(DRAG_OVER, false);
			}

			@Override
			public void onDragDrop(@Nonnull Region region, @Nonnull DragEvent event, @Nonnull List<Path> files) {
				importPane.pseudoClassStateChanged(DRAG_OVER, false);
				if (!files.isEmpty())
					openActions.openPaths(files.getFirst(), files.subList(1, files.size()));
			}
		});

		BoundHyperlink tutorial = new BoundHyperlink(getBinding("welcome.learn.tutorial"),
				new FontIconView(CarbonIcons.PEDESTRIAN_CHILD),
				() -> ThreadUtil.run(() -> workspaceManager.setCurrent(tutorialWorkspaceBuilder.generateWorkspace())));
		tutorial.disableProperty().bind(openActions.loadingProperty());
		BoundHyperlink guide = new BoundHyperlink(getBinding("welcome.learn.guide"),
				new FontIconView(CarbonIcons.NOTEBOOK_REFERENCE), "https://recaf.coley.software/user/index.html");
		BoundHyperlink shortcuts = new BoundHyperlink(getBinding("menu.help.shortcuts"),
				new FontIconView(CarbonIcons.KEYBOARD), () -> actions.openConfig(keybindings));
		FlowPane help = new FlowPane(14, 4, tutorial, guide, shortcuts);
		help.getStyleClass().add("welcome-help");

		Label recentTitle = new BoundLabel(getBinding("welcome.recent"));
		recentTitle.getStyleClass().add("welcome-section-title");
		recentTitle.setWrapText(true);
		VBox recents = new VBox(3);
		recents.getStyleClass().add("welcome-recents");
		recents.disableProperty().bind(openActions.loadingProperty());
		var models = recentFiles.getRecentWorkspaces().getValue().stream()
				.filter(RecentFilesConfig.WorkspaceModel::canLoadWorkspace)
				.limit(MAX_RECENT_ENTRIES)
				.toList();
		if (models.isEmpty()) {
			Label empty = new BoundLabel(getBinding("welcome.norecent"));
			empty.getStyleClass().addAll("welcome-secondary", "welcome-recents-empty");
			empty.setWrapText(true);
			recents.getChildren().add(empty);
		} else {
			for (var model : models)
				recents.getChildren().add(recentEntry(model, openActions));
		}

		VBox content = new VBox(16, brand, importPane, help, new VBox(6, recentTitle, recents));
		content.setMaxWidth(720);
		content.setMinWidth(0);
		content.getStyleClass().add("welcome-content");
		StackPane page = new StackPane(content);
		page.setAlignment(Pos.TOP_CENTER);
		ScrollPane scroll = new ScrollPane(page);
		scroll.setFitToWidth(true);
		scroll.setFitToHeight(true);
		scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
		scroll.setFocusTraversable(false);
		getStyleClass().add("welcome-pane");
		setCenter(scroll);
	}

	private static Node recentEntry(RecentFilesConfig.WorkspaceModel model, WorkspaceOpenActions openActions) {
		String location = model.primary().path();
		Path path = Path.of(location);
		int libraryCount = model.libraries().size();
		String displayName = model.primary().getSimpleName();
		if (libraryCount > 0)
			displayName += " + " + libraryCount;
		Label name = new Label(displayName);
		name.getStyleClass().add("welcome-recent-name");
		Label detail = new Label(location);
		detail.getStyleClass().add("welcome-secondary");
		detail.setTextOverrun(OverrunStyle.CENTER_ELLIPSIS);

		VBox text = new VBox(2, name, detail);
		text.setMinWidth(0);
		HBox.setHgrow(text, Priority.ALWAYS);
		Node fileIcon = Icons.getIconView(Files.isDirectory(path) ? Icons.FOLDER :
				Icons.getIconPathForFileExtension(IOUtil.getExtension(location)));
		HBox row = new HBox(10, fileIcon, text, new FontIconView(CarbonIcons.ARROW_RIGHT));
		row.setAlignment(Pos.CENTER_LEFT);

		ActionButton button = new ActionButton(row, () -> openActions.openPaths(path, model.libraries().stream()
				.map(library -> Path.of(library.path())).toList()));
		button.getStyleClass().add("welcome-recent-entry");
		button.setMinWidth(0);
		button.setMaxWidth(Double.MAX_VALUE);
		button.setAccessibleText(displayName + ", " + location);
		button.setTooltip(new Tooltip(location));
		return button;
	}

	@Nonnull
	@Override
	public PathNode<?> getPath() {
		return PathNodes.unique("welcome");
	}

	@Nonnull
	@Override
	public Collection<Navigable> getNavigableChildren() {
		return List.of();
	}

	@Override
	public void disable() {
		// The welcome pane is replaced when a workspace opens.
	}
}
