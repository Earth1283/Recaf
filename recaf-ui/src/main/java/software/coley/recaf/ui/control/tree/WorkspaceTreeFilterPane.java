package software.coley.recaf.ui.control.tree;

import atlantafx.base.controls.CustomTextField;
import atlantafx.base.theme.Styles;
import jakarta.annotation.Nonnull;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.geometry.Pos;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeItem;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import org.kordamp.ikonli.carbonicons.CarbonIcons;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.DirectoryPathNode;
import software.coley.recaf.path.FilePathNode;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.ui.control.ActionButton;
import software.coley.recaf.ui.control.FontIconView;
import software.coley.recaf.ui.control.PathNodeTree;
import software.coley.recaf.util.Lang;

import java.util.Locale;
import java.util.function.Predicate;

/**
 * Pane component to filter what is visible in a workspace-backed {@link PathNodeTree}.
 *
 * @author Matt Coley
 */
public class WorkspaceTreeFilterPane extends BorderPane {
	/** Style class name for the filter pane. */
	public static final String PANE_STYLE_CLASS = "workspace-filter-pane";
	/** Style class name for the filter text field. */
	public static final String TEXT_STYLE_CLASS = "workspace-filter-text";

	private final ObjectProperty<Predicate<TreeItem<PathNode<?>>>> currentPredicate = new SimpleObjectProperty<>();
	private final SimpleBooleanProperty caseSensitivity = new SimpleBooleanProperty(false);
	private final CustomTextField textField = new CustomTextField();

	/**
	 * @param tree
	 * 		Tree to filter.
	 */
	public WorkspaceTreeFilterPane(@Nonnull PathNodeTree tree) {
		ToggleButton toggleSensitivity = new ToggleButton();
		toggleSensitivity.setGraphic(new FontIconView(CarbonIcons.LETTER_CC));
		toggleSensitivity.selectedProperty().bindBidirectional(caseSensitivity);
		toggleSensitivity.accessibleTextProperty().bind(Lang.getBinding("misc.casesensitive"));
		Tooltip sensitivityTooltip = new Tooltip();
		sensitivityTooltip.textProperty().bind(toggleSensitivity.accessibleTextProperty());
		toggleSensitivity.setTooltip(sensitivityTooltip);
		toggleSensitivity.getStyleClass().addAll(Styles.BUTTON_ICON, Styles.FLAT, Styles.SMALL);

		ActionButton clear = new ActionButton(CarbonIcons.CLOSE, () -> {
			textField.requestFocus();
			textField.clear();
		}).withTooltip("workspace.filter-clear");
		clear.getStyleClass().addAll(Styles.BUTTON_ICON, Styles.FLAT, Styles.SMALL);
		clear.accessibleTextProperty().bind(Lang.getBinding("workspace.filter-clear"));
		clear.visibleProperty().bind(textField.textProperty().isNotEmpty());
		clear.managedProperty().bind(clear.visibleProperty());
		HBox controls = new HBox(clear, toggleSensitivity);
		controls.setAlignment(Pos.CENTER);
		textField.rightProperty().set(controls);

		textField.promptTextProperty().bind(Lang.getBinding("workspace.filter-prompt"));
		textField.accessibleTextProperty().bind(textField.promptTextProperty());
		setCenter(textField);
		getStyleClass().add(PANE_STYLE_CLASS);
		textField.getStyleClass().add(TEXT_STYLE_CLASS);

		textField.textProperty().addListener((ob, old, cur) -> update(tree));
		caseSensitivity.addListener((ob, old, cur) -> update(tree));
		tree.rootProperty().addListener((ob, old, cur) -> update(tree));
	}

	/**
	 * @return Current predicate assigned to the workspace tree as a filter.
	 */
	@Nonnull
	public ObjectProperty<Predicate<TreeItem<PathNode<?>>>> currentPredicateProperty() {
		return currentPredicate;
	}

	/**
	 * @return Text field for filtering by path names.
	 */
	@Nonnull
	public TextField getTextField() {
		return textField;
	}

	private void update(@Nonnull PathNodeTree tree) {
		if (!(tree.getRoot() instanceof WorkspaceTreeNode root)) {
			currentPredicate.set(null);
			return;
		}

		ObjectProperty<Predicate<TreeItem<PathNode<?>>>> rootPredicate = root.predicateProperty();
		if (textField.getText().isEmpty()) {
			rootPredicate.set(null);
			currentPredicate.set(null);
		} else {
			Predicate<TreeItem<PathNode<?>>> matcher = this::match;
			rootPredicate.set(matcher);
			currentPredicate.set(matcher);
		}
	}

	private boolean match(@Nonnull TreeItem<PathNode<?>> item) {
		PathNode<?> node = item.getValue();
		String path = switch (node) {
			case DirectoryPathNode directoryNode -> directoryNode.getValue();
			case ClassPathNode classPathNode -> classPathNode.getValue().getName();
			case FilePathNode filePathNode -> filePathNode.getValue().getName();
			case null, default -> null;
		};

		// Some PathNode types do not correlate to things that can be represented as file paths.
		// For instance, the actual file bundle containing files, can't represent that because it is
		// effectively the root.
		//
		// When we find a PathNode that does not have a "file path" like string, we will only show it
		// if it has children. This will hide trees that don't have any actual results in them.
		if (path == null) return !item.getChildren().isEmpty();

		// Otherwise, for things like classes and files, we'll match their path in their respective bundles
		// to the text-field input.
		return caseSensitivity.get() ?
				path.contains(textField.getText()) :
				path.toLowerCase(Locale.ROOT).contains(textField.getText().toLowerCase(Locale.ROOT));
	}
}
