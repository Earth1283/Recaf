package software.coley.recaf.ui;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.stage.Window;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.services.window.WindowManager;
import software.coley.recaf.ui.config.RecentFilesConfig;
import software.coley.recaf.ui.pane.WorkspaceBuilderPane;
import software.coley.recaf.ui.window.RecafScene;
import software.coley.recaf.ui.window.RecafStage;
import software.coley.recaf.util.DirectoryChooserBuilder;
import software.coley.recaf.util.ErrorDialogs;
import software.coley.recaf.util.FileChooserBuilder;
import software.coley.recaf.util.FxThreadUtil;
import software.coley.recaf.util.Lang;
import software.coley.recaf.workspace.PathLoadingManager;

import java.io.File;
import java.nio.file.Path;
import java.util.List;

/**
 * Shared workspace opening actions for the welcome screen and File menu.
 */
@ApplicationScoped
public class WorkspaceOpenActions {
	private static final Logger logger = Logging.get(WorkspaceOpenActions.class);
	private final ReadOnlyBooleanWrapper loading = new ReadOnlyBooleanWrapper();
	private final PathLoadingManager pathLoadingManager;
	private final RecentFilesConfig recentFiles;
	private final WindowManager windowManager;

	@Inject
	public WorkspaceOpenActions(PathLoadingManager pathLoadingManager, RecentFilesConfig recentFiles, WindowManager windowManager) {
		this.pathLoadingManager = pathLoadingManager;
		this.recentFiles = recentFiles;
		this.windowManager = windowManager;
	}

	/** @return Whether a direct import is in progress. */
	@Nonnull
	public ReadOnlyBooleanProperty loadingProperty() {
		return loading.getReadOnlyProperty();
	}

	/** Open a single file from a native file chooser. */
	public void openFile() {
		if (loading.get()) return;
		File file = new FileChooserBuilder()
				.setInitialDirectory(recentFiles.getLastWorkspaceOpenDirectory())
				.setTitle(Lang.get("menu.file.openfile"))
				.open(windowManager.getMainWindow());
		openSelection(file);
	}

	/** Open a directory from a native directory chooser. */
	public void openFolder() {
		if (loading.get()) return;
		File folder = new DirectoryChooserBuilder()
				.setInitialDirectory(recentFiles.getLastWorkspaceOpenDirectory())
				.setTitle(Lang.get("menu.file.openfolder"))
				.pick(windowManager.getMainWindow());
		openSelection(folder);
	}

	/** Open the workspace builder for choosing a primary input and libraries. */
	public void openBuilder() {
		if (loading.get()) return;
		RecafStage stage = new RecafStage().hideOnEscape();
		Window owner = windowManager.getMainWindow();
		stage.initOwner(owner);
		windowManager.registerAnonymous(stage);
		WorkspaceBuilderPane root = new WorkspaceBuilderPane(pathLoadingManager, recentFiles, () -> FxThreadUtil.run(stage::close));
		stage.titleProperty().bind(Lang.getBinding("dialog.title.create-workspace"));
		stage.setScene(new RecafScene(root));
		stage.setMinWidth(650);
		stage.setMinHeight(400);
		stage.show();
	}

	/**
	 * Open a workspace from local paths on the workspace import thread.
	 *
	 * @param primary
	 * 		Main workspace input.
	 * @param supporting
	 * 		Additional workspace inputs.
	 */
	public void openPaths(@Nonnull Path primary, @Nonnull List<Path> supporting) {
		if (loading.get()) return;
		loading.set(true);
		pathLoadingManager.asyncNewWorkspace(primary, List.copyOf(supporting), error -> {
			logger.error("Failed to open workspace for '{}'", primary, error);
			ErrorDialogs.show(Lang.getBinding("dialog.error.loadworkspace.title"),
					Lang.getBinding("dialog.error.loadworkspace.header"),
					Lang.getBinding("dialog.error.loadworkspace.content"), error);
		}).whenComplete((workspace, error) -> FxThreadUtil.set(loading, false));
	}

	private void openSelection(@Nullable File selection) {
		if (selection == null) return;
		String parent = selection.getParent();
		if (parent != null)
			recentFiles.getLastWorkspaceOpenDirectory().setValue(parent);
		openPaths(selection.toPath(), List.of());
	}
}
