package software.coley.recaf.ui.window;

import atlantafx.base.controls.ModalPane;
import atlantafx.base.controls.Popover;
import atlantafx.base.controls.Spacer;
import atlantafx.base.theme.Styles;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.Dependent;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleIntegerProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Group;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextField;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.WindowEvent;
import javafx.util.Duration;
import org.kordamp.ikonli.carbonicons.CarbonIcons;
import software.coley.observables.ObservableObject;
import software.coley.recaf.analytics.logging.DebuggingLogger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.config.BasicConfigContainer;
import software.coley.recaf.config.BasicConfigValue;
import software.coley.recaf.config.ConfigContainer;
import software.coley.recaf.config.ConfigGroups;
import software.coley.recaf.config.ConfigValue;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.services.assembler.AssemblerPipelineManager;
import software.coley.recaf.services.assembler.JvmAssemblerPipeline;
import software.coley.recaf.services.cell.CellConfigurationService;
import software.coley.recaf.services.config.ConfigComponentFactory;
import software.coley.recaf.services.config.ConfigComponentManager;
import software.coley.recaf.services.deobfuscation.transform.generic.BitwiseFoldingTransformer;
import software.coley.recaf.services.decompile.DecompilerManager;
import software.coley.recaf.services.decompile.JvmDecompiler;
import software.coley.recaf.services.info.association.FileTypeSyntaxAssociationService;
import software.coley.recaf.services.navigation.Actions;
import software.coley.recaf.services.transform.CancellableTransformationFeedback;
import software.coley.recaf.services.transform.ClassTransformer;
import software.coley.recaf.services.transform.CollectionTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformResult;
import software.coley.recaf.services.transform.TransformationApplier;
import software.coley.recaf.services.transform.TransformationApplierService;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.services.transform.TransformationFeedback;
import software.coley.recaf.services.transform.TransformationManager;
import software.coley.recaf.services.transform.TransformationParameter;
import software.coley.recaf.services.transform.TransformationParameters;
import software.coley.recaf.services.transform.TransformationPreset;
import software.coley.recaf.services.transform.TransformationPreset.TransformerPreset;
import software.coley.recaf.services.transform.TransformationPresetManager;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.ui.LanguageStylesheets;
import software.coley.recaf.ui.config.WorkspaceExplorerConfig;
import software.coley.recaf.ui.control.ActionButton;
import software.coley.recaf.ui.control.BoundIntSpinner;
import software.coley.recaf.ui.control.BoundLabel;
import software.coley.recaf.ui.control.FontIconView;
import software.coley.recaf.ui.control.ReorderableListCell;
import software.coley.recaf.ui.control.popup.ClassSelectionPopup;
import software.coley.recaf.ui.control.popup.NamePopup;
import software.coley.recaf.ui.control.richtext.Editor;
import software.coley.recaf.ui.control.richtext.bracket.SelectedBracketTracking;
import software.coley.recaf.ui.control.richtext.highlight.SelectedWordHighlighting;
import software.coley.recaf.ui.control.richtext.search.SearchBar;
import software.coley.recaf.ui.pane.editing.text.TextConfig;
import software.coley.recaf.util.ErrorDialogs;
import software.coley.recaf.util.FxThreadUtil;
import software.coley.recaf.util.Lang;
import software.coley.recaf.util.StringUtil;
import software.coley.recaf.util.threading.Batch;
import software.coley.recaf.util.threading.ThreadPoolFactory;
import software.coley.recaf.util.threading.ThreadUtil;
import software.coley.recaf.workspace.model.BasicWorkspace;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.BasicJvmClassBundle;
import software.coley.recaf.workspace.model.bundle.ClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResourceBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static software.coley.recaf.util.StringUtil.startsWithAny;

/**
 * Window for applying transformations <i>(Primarily with the intent to deobfuscate)</i> to a workspace.
 *
 * @author Matt Coley
 */
@Dependent
public class DeobfuscationWindow extends RecafStage {
	private static final DebuggingLogger logger = Logging.get(DeobfuscationWindow.class);

	private static final int MAX_PASSES = 50;

	private final TransformationManager transformationManager;
	private final TransformationApplierService transformationApplierService;
	private final WorkspaceManager workspaceManager;
	private final DecompilerManager decompilerManager;
	private final AssemblerPipelineManager assemblerPipelineManager;
	private final ConfigComponentManager configComponentManager;
	private final TransformationPresetManager presetManager;
	private final FileTypeSyntaxAssociationService languageAssociation;
	private final Actions actions;
	private final CellConfigurationService configurationService;
	private final WorkspaceExplorerConfig explorerConfig;

	private final List<TransformerDescriptor> descriptors;
	private final ObservableList<SelectedTransformer> selectedTransformers = FXCollections.observableArrayList();
	private final BooleanProperty hasSelection = new SimpleBooleanProperty();
	private final IntegerProperty maxPasses = new SimpleIntegerProperty(5);
	private final BooleanProperty dropFaultyClasses = new SimpleBooleanProperty();
	private final BooleanProperty previewOnly = new SimpleBooleanProperty();
	private final ObjectProperty<TransformationPreset.ScopeMode> scopeMode = new SimpleObjectProperty<>(TransformationPreset.ScopeMode.NONE);
	private final StringProperty packagePrefixes = new SimpleStringProperty("");
	private final ObjectProperty<FullFeedback> transformFeedback = new SimpleObjectProperty<>();
	private final BooleanProperty transformRunning = new SimpleBooleanProperty();

	private final BorderPane stage1Pane = new BorderPane();
	private final BorderPane stage2Pane = new BorderPane();
	private final StackPane root = new StackPane();
	private final VBox bitwiseOptions = new VBox(8);
	private final TransformPreview beforePreview;
	private final TransformPreview afterPreview;
	private final DeobfuscationDiffPane diffPreview;
	private final PauseTransition prefixRefresh = new PauseTransition(Duration.millis(250));
	private PreviewText beforeText;
	private PreviewText afterText;
	private boolean updatingProfile;
	private Popover activeTransformerInfoPopover;
	private TreeView<TransformerTreeNode> availableTree;

	private final ObjectProperty<ClassInfo> previewClass = new SimpleObjectProperty<>();

	@Inject
	public DeobfuscationWindow(@Nonnull TransformationManager transformationManager,
	                           @Nonnull TransformationApplierService transformationApplierService,
	                           @Nonnull WorkspaceManager workspaceManager,
	                           @Nonnull DecompilerManager decompilerManager,
	                           @Nonnull AssemblerPipelineManager assemblerPipelineManager,
	                           @Nonnull ConfigComponentManager configComponentManager,
	                           @Nonnull TransformationPresetManager presetManager,
	                           @Nonnull FileTypeSyntaxAssociationService languageAssociation,
	                           @Nonnull CellConfigurationService configurationService,
	                           @Nonnull Actions actions,
	                           @Nonnull TextConfig textConfig,
	                           @Nonnull WorkspaceExplorerConfig explorerConfig,
	                           @Nonnull Instance<SearchBar> searchBarProvider) {
		this.transformationManager = transformationManager;
		this.transformationApplierService = transformationApplierService;
		this.workspaceManager = workspaceManager;
		this.decompilerManager = decompilerManager;
		this.assemblerPipelineManager = assemblerPipelineManager;
		this.configComponentManager = configComponentManager;
		this.presetManager = presetManager;
		this.languageAssociation = languageAssociation;
		this.actions = actions;
		this.configurationService = configurationService;
		this.explorerConfig = explorerConfig;

		// Build the flat, sorted descriptor list from every registered JVM transformer.
		descriptors = transformationManager.getJvmClassTransformers().stream()
				.map(this::instantiateDescriptor)
				.filter(Objects::nonNull)
				.sorted(Comparator.comparing(TransformerDescriptor::name, String.CASE_INSENSITIVE_ORDER)
						.thenComparing(d -> d.type().getName()))
				.toList();

		diffPreview = new DeobfuscationDiffPane(searchBarProvider);
		beforePreview = new TransformPreview(languageAssociation, textConfig, searchBarProvider, false);
		afterPreview = new TransformPreview(languageAssociation, textConfig, searchBarProvider, true);
		addEventHandler(WindowEvent.WINDOW_HIDDEN, event -> {
			beforePreview.close();
			afterPreview.close();
			diffPreview.close();
			prefixRefresh.stop();
		});

		setupStage1();
		setupStage2();
		setupProgressModal();

		// Gate stage actions on whether any transformer is selected and keep the available tree synchronized.
		selectedTransformers.addListener((ListChangeListener<SelectedTransformer>) change -> {
			hasSelection.set(!selectedTransformers.isEmpty());
			availableTree.refresh();
		});
		hasSelection.set(false);

		root.getChildren().addAll(stage1Pane, stage2Pane);
		showStage1();

		titleProperty().bind(Lang.getBinding("deobf"));
		setScene(new RecafScene(root, 1200, 800));
		setWidth(1200);
		setHeight(800);
	}

	/**
	 * @param type
	 * 		Transformer type to instantiate.
	 *
	 * @return Instantiated transformer descriptor, or {@code null} if instantiation fails or the type is skipped.
	 */
	@Nullable
	private TransformerDescriptor instantiateDescriptor(@Nonnull Class<? extends JvmClassTransformer> type) {
		try {
			JvmClassTransformer instance = transformationManager.newJvmTransformer(type);
			String identifier = instance.identifier();
			return new TransformerDescriptor(type, instance, identifier, Lang.get("deobf." + identifier), instance.getParameterDefinitions());
		} catch (TransformationException e) {
			logger.error("Failed to initialize instance of {}", type, e);
			return null;
		}
	}

	/**
	 * Builds stage 1 controls.
	 */
	private void setupStage1() {
		// Stage 1: transformer selection, ordering, and parameter editing
		BoundLabel title = new BoundLabel(Lang.getBinding("deobf.stage.selection"));
		title.getStyleClass().add(Styles.TITLE_4);
		title.setPadding(new Insets(0, 0, 5, 5));

		availableTree = new TreeView<>(buildTransformerTree(descriptors));
		availableTree.getStyleClass().add(Styles.DENSE);
		availableTree.setShowRoot(false);
		availableTree.setCellFactory(view -> new TreeCell<>() {
			private HBox rowGraphic;

			@Override
			protected void updateItem(TransformerTreeNode item, boolean isEmpty) {
				TransformerTreeNode oldItem = getItem();

				super.updateItem(item, isEmpty);

				if (item == null || isEmpty) {
					clearRowGraphic();
					setText(null);
					setGraphic(null);
					return;
				}

				// The uniform gap makes the text vs text+graphic lines align better vertically.
				int gap = 8;
				setGraphicTextGap(gap);

				// Skip re-rendering if the item is the same as before.
				// Otherwise, you'll see a flicker for a split second which is annoying...
				TransformerDescriptor descriptor = item.descriptor();
				if (item.equals(oldItem)) {
					// We may still need to update the toggle state if the selection changed.
					if (descriptor != null
							&& getGraphic() instanceof HBox graphic
							&& !graphic.getChildren().isEmpty()
							&& graphic.getChildren().getFirst() instanceof CheckBox toggle)
						toggle.setSelected(findSelected(descriptor) != null);

					return;
				}

				if (descriptor == null) {
					clearRowGraphic();
					setText(item.name());
					setGraphic(null);
					return;
				}

				CheckBox toggle = new CheckBox();
				toggle.setSelected(findSelected(descriptor) != null);
				toggle.setOnAction(e -> {
					// We use 'onAction' over a binding on 'selectedProperty' because the
					// binding will trigger when the cell is recycled and re-rendered while
					// the action event only fires when the user clicks the toggle.
					if (toggle.isSelected())
						select(descriptor);
					else
						deselect(descriptor);
				});

				Region spacer = new Region();
				HBox.setHgrow(spacer, Priority.ALWAYS);
				HBox graphic = new HBox(gap, toggle, new Label(descriptor.name()), spacer);
				graphic.setAlignment(Pos.CENTER_LEFT);
				graphic.setPadding(new Insets(0, 6, 0, 0));

				if (!descriptor.parameters().isEmpty()) {
					Button[] settingsRef = new Button[1];
					Button settings = new ActionButton(CarbonIcons.SETTINGS, () -> showParameterEditor(descriptor, settingsRef[0]));
					settingsRef[0] = settings;
					settings.getStyleClass().addAll(Styles.BUTTON_ICON, Styles.ACCENT, Styles.FLAT);
					settings.disableProperty().bind(toggle.selectedProperty().not());
					settings.setFocusTraversable(false);
					graphic.getChildren().add(settings);
				}

				Button[] infoRef = new Button[1];
				ActionButton info = new ActionButton(CarbonIcons.INFORMATION, () -> showTransformerInfo(descriptor, infoRef[0]));
				infoRef[0] = info;
				info.getStyleClass().addAll(Styles.BUTTON_ICON, Styles.ACCENT, Styles.FLAT);
				info.setTooltip(new Tooltip(Lang.get("deobf.info.button")));
				info.setFocusTraversable(false);
				graphic.getChildren().add(info);
				setRowGraphic(graphic);
			}

			/**
			 * Sets the row graphic for this cell and binds its width to the available tree width
			 * minus the depth of this cell in the tree.
			 *
			 * @param graphic
			 * 		Graphic to set for this cell.
			 */
			private void setRowGraphic(@Nonnull HBox graphic) {
				if (rowGraphic != null)
					rowGraphic.prefWidthProperty().unbind();
				rowGraphic = graphic;
				int level = 0;
				for (TreeItem<TransformerTreeNode> treeItem = getTreeItem(); treeItem != null && treeItem.getParent() != null; treeItem = treeItem.getParent())
					level++;
				int treeDepth = level;
				graphic.prefWidthProperty().bind(Bindings.createDoubleBinding(
						() -> Math.max(0, availableTree.getWidth() - 16 - treeDepth * 18),
						availableTree.widthProperty()));
				setText(null);
				setGraphic(graphic);
			}

			/**
			 * Clears the row graphic for this cell and unbinds its width property.
			 */
			private void clearRowGraphic() {
				if (rowGraphic != null) {
					rowGraphic.prefWidthProperty().unbind();
					rowGraphic = null;
				}
			}
		});

		BorderPane availablePane = new BorderPane();
		availablePane.setTop(new BoundLabel(Lang.getBinding("deobf.selection.title")));
		availablePane.setCenter(availableTree);
		Button selectAll = new ActionButton(CarbonIcons.ADD, Lang.getBinding("deobf.selection.all"), () -> selectAll(false));
		Button selectAllRecommended = new ActionButton(CarbonIcons.CLEAN,
				Lang.getBinding("deobf.selection.all-recommended"), () -> selectAll(true));
		selectAll.setDisable(descriptors.isEmpty());
		selectAllRecommended.setDisable(descriptors.isEmpty());
		FlowPane selectionActions = new FlowPane(8, 8, selectAll, selectAllRecommended);
		selectionActions.setPadding(new Insets(8, 0, 0, 0));
		availablePane.setBottom(selectionActions);

		ListView<SelectedTransformer> orderList = new ListView<>(selectedTransformers);
		orderList.setCellFactory(view -> new ReorderableListCell<>() {
			@Override
			protected void updateItem(SelectedTransformer item, boolean isEmpty) {
				super.updateItem(item, isEmpty);
				if (item == null || isEmpty) {
					setText(null);
					setGraphic(null);
					return;
				}

				VBox content = new VBox();
				content.setPadding(new Insets(10));
				content.setSpacing(10);
				content.setAlignment(Pos.CENTER_LEFT);
				content.getChildren().add(new Label(item.descriptor().name()));

				List<String> missingPredecessors = findMissingPredecessors(item);
				List<String> missingSuccessors = findMissingSuccessors(item);
				addRecommendationLabels(content, Lang.get("deobf.order.pre"), missingPredecessors);
				addRecommendationLabels(content, Lang.get("deobf.order.suc"), missingSuccessors);
				setGraphic(content);
			}
		});

		// Stage actions:
		//  - Sort transformers by recommended order.
		//  - Go to stage 2
		Button sortRecommended = new ActionButton(CarbonIcons.CLEAN, Lang.getBinding("deobf.sort-recommended"), this::sortRecommended);
		sortRecommended.disableProperty().bind(hasSelection.not());
		Button next = new ActionButton(CarbonIcons.ARROW_RIGHT, Lang.getBinding("deobf.next"), this::showStage2);
		next.disableProperty().bind(hasSelection.not());

		HBox actions = new HBox(8, sortRecommended, new Spacer(), next);
		actions.setAlignment(Pos.CENTER_RIGHT);
		actions.setPadding(new Insets(8, 0, 0, 0));

		BorderPane orderPane = new BorderPane();
		orderPane.setTop(new BoundLabel(Lang.getBinding("deobf.order.title")));
		orderPane.setCenter(orderList);
		orderPane.setBottom(actions);
		((Region) availablePane.getTop()).setPadding(new Insets(0, 0, 10, 1));
		((Region) orderPane.getTop()).setPadding(new Insets(0, 0, 10, 1));

		HBox split = new HBox(availablePane, orderPane);
		split.setSpacing(8);
		split.setPadding(new Insets(4));
		HBox.setHgrow(availablePane, javafx.scene.layout.Priority.ALWAYS);
		HBox.setHgrow(orderPane, javafx.scene.layout.Priority.ALWAYS);

		stage1Pane.setPadding(new Insets(4));
		stage1Pane.setTop(title);
		stage1Pane.setCenter(split);
	}

	/**
	 * Builds stage 2 controls: the before/after preview tabs and the transformation scope.
	 */
	private void setupStage2() {
		// Stage 2: preview and scope filtering
		BoundLabel title = new BoundLabel(Lang.getBinding("deobf.stage.preview"));
		title.getStyleClass().add(Styles.TITLE_4);
		title.setPadding(new Insets(0, 0, 5, 5));

		Tab beforeTab = new Tab();
		Tab afterTab = new Tab();
		Tab diffTab = new Tab();
		beforeTab.setClosable(false);
		afterTab.setClosable(false);
		diffTab.setClosable(false);
		beforeTab.setContent(beforePreview);
		afterTab.setContent(afterPreview);
		diffTab.setContent(diffPreview);
		diffTab.textProperty().bind(Lang.getBinding("deobf.diff"));
		diffTab.setOnSelectionChanged(_ -> diffPreview.setActive(diffTab.isSelected()));
		beforeTab.textProperty().bind(Lang.getBinding("misc.before"));
		afterTab.textProperty().bind(Lang.getBinding("misc.after"));
		beforeTab.setGraphic(new FontIconView(CarbonIcons.LICENSE));
		afterTab.setGraphic(new FontIconView(CarbonIcons.LICENSE_MAINTENANCE));
		TabPane tabs = new TabPane(beforeTab, afterTab, diffTab);
		tabs.getSelectionModel().select(afterTab);

		// Preview tools:
		//  - Pick class from workspace
		//  - Toggle preview mode between decompiler/disassembler
		Button pickClass = new ActionButton(CarbonIcons.ADD, Lang.getBinding("deobf.preview.pick"), this::pickPreviewClass);
		Button togglePreview = new ActionButton(CarbonIcons.ARROWS_HORIZONTAL, Lang.getBinding("deobf.preview.toggle-mode"), () -> {
			beforePreview.togglePreviewMode();
			afterPreview.togglePreviewMode();
		});
		pickClass.setMaxWidth(Double.MAX_VALUE);
		togglePreview.setMaxWidth(Double.MAX_VALUE);
		VBox previewTools = new VBox(8, pickClass, togglePreview);
		previewTools.setAlignment(Pos.CENTER_LEFT);
		previewTools.setPadding(new Insets(0, 4, 4, 4));

		// Scope controls:
		//  - Whitelist packages
		//  - Blacklist packages
		BoundIntSpinner maxPassesSpinner = new BoundIntSpinner(maxPasses, 1, MAX_PASSES);
		CheckBox dropFaulty = new CheckBox();
		dropFaulty.selectedProperty().bindBidirectional(dropFaultyClasses);
		dropFaulty.textProperty().bind(Lang.getBinding("deobf.scope.drop-faulty"));
		CheckBox runOnPreviewOnly = new CheckBox();
		runOnPreviewOnly.selectedProperty().bindBidirectional(previewOnly);
		runOnPreviewOnly.textProperty().bind(Lang.getBinding("deobf.preview.only"));
		Tooltip previewOnlyHint = new Tooltip();
		previewOnlyHint.textProperty().bind(Lang.getBinding("deobf.preview.only.description"));
		runOnPreviewOnly.setTooltip(previewOnlyHint);

		ComboBox<TransformationPreset.ScopeMode> scopeCombo = new ComboBox<>();
		scopeCombo.setMaxWidth(Integer.MAX_VALUE);
		scopeCombo.getItems().addAll(TransformationPreset.ScopeMode.values());
		scopeCombo.getSelectionModel().select(scopeMode.get());
		scopeCombo.getSelectionModel().selectedItemProperty().addListener((ob, old, cur) -> {
			if (cur != null)
				scopeMode.set(cur);
		});
		scopeMode.addListener((ob, old, cur) -> {
			if (scopeCombo.getSelectionModel().getSelectedItem() != cur)
				scopeCombo.getSelectionModel().select(cur);
		});
		scopeCombo.setButtonCell(new ScopeModeCell());
		scopeCombo.setCellFactory(v -> new ScopeModeCell());

		TextField packageField = new TextField();
		packageField.textProperty().bindBidirectional(packagePrefixes);
		packageField.setPromptText(Lang.get("deobf.scope.packages"));

		GridPane scope = new GridPane();
		ColumnConstraints col1 = new ColumnConstraints();
		ColumnConstraints col2 = new ColumnConstraints();
		col1.setFillWidth(true);
		col2.setFillWidth(true);
		col1.setHgrow(Priority.ALWAYS);
		scope.getColumnConstraints().addAll(col1, col2);
		scope.setHgap(8);
		scope.setVgap(8);
		scope.setPadding(new Insets(4));
		scope.add(new BoundLabel(Lang.getBinding("deobf.max-passes")), 0, 0);
		scope.add(maxPassesSpinner, 1, 0);
		scope.add(runOnPreviewOnly, 0, 1, 2, 1);
		scope.add(dropFaulty, 0, 2, 2, 1);
		scope.add(new BoundLabel(Lang.getBinding("deobf.scope.mode")), 0, 3);
		scope.add(scopeCombo, 1, 3);
		scope.add(packageField, 0, 4, 2, 1);

		// Stack the preview toolbar above the scope grid in the sidebar.
		VBox side = new VBox(8, previewTools, bitwiseOptions, scope);
		side.setFillWidth(true);
		side.setPadding(new Insets(4));
		BorderPane sideWrapper = new BorderPane(side);

		// Bottom tools:
		//  - Go to stage 1 (change transformer selection/order)
		//  - Save preset for later use
		//  - Run the preview or apply to workspace
		Button back = new ActionButton(CarbonIcons.ARROW_LEFT, Lang.getBinding("deobf.back"), this::showStage1);
		Button savePreset = new ActionButton(CarbonIcons.SAVE, Lang.getBinding("deobf.save-preset"), this::savePreset);
		Button apply = new ActionButton(CarbonIcons.PLAY, () -> {
			if (previewOnly.get()) {
				tabs.getSelectionModel().select(afterTab);
				afterPreview.updatePreview();
			} else {
				ThreadUtil.run(this::applyToWorkspace);
			}
		});
		apply.textProperty().bind(Bindings.when(previewOnly)
				.then(Lang.getBinding("deobf.preview.run"))
				.otherwise(Lang.getBinding("deobf.apply")));
		savePreset.disableProperty().bind(hasSelection.not());
		apply.disableProperty().bind(hasSelection.not().or(transformRunning)
				.or(previewOnly.and(previewClass.isNull())));
		runOnPreviewOnly.disableProperty().bind(transformRunning);
		HBox bottom = new HBox(8, back, new Spacer(), savePreset, new Spacer(), apply);
		bottom.setAlignment(Pos.CENTER_RIGHT);
		bottom.setPadding(new Insets(4));

		BorderPane previewPane = new BorderPane();
		previewPane.setCenter(tabs);
		previewPane.getStyleClass().add(Styles.BORDER_DEFAULT);
		sideWrapper.setBottom(bottom);

		HBox split = new HBox(previewPane, sideWrapper);
		split.setSpacing(8);
		split.setPadding(new Insets(4));
		HBox.setHgrow(previewPane, javafx.scene.layout.Priority.ALWAYS);

		stage2Pane.setTop(title);
		stage2Pane.setCenter(split);

		// Refresh previews whenever the execution profile changes.
		ListChangeListener<SelectedTransformer> selectionListener = change -> {
			refreshBitwiseOptions();
			refreshTransformedPreview();
		};
		selectedTransformers.addListener(selectionListener);
		maxPasses.addListener((ob, old, cur) -> refreshTransformedPreview());
		dropFaultyClasses.addListener((ob, old, cur) -> refreshTransformedPreview());
		scopeMode.addListener((ob, old, cur) -> refreshTransformedPreview());
		prefixRefresh.setOnFinished(_ -> refreshTransformedPreview());
		packagePrefixes.addListener((ob, old, cur) -> {
			if (!updatingProfile) {
				afterPreview.invalidate();
				prefixRefresh.playFromStart();
			}
		});
		refreshBitwiseOptions();
	}

	private void refreshTransformedPreview() {
		if (!updatingProfile) {
			prefixRefresh.stop();
			afterPreview.updatePreview();
		}
	}

	private void clearDiff(boolean after) {
		if (after) afterText = null;
		else beforeText = null;
		diffPreview.clear(previewClass.get() == null ? "deobf.preview.noselection" : "deobf.diff.waiting");
	}

	private void publishPreview(boolean after, PreviewText text) {
		if (after) afterText = text;
		else beforeText = text;
		if (beforeText != null && afterText != null && beforeText.original() == afterText.original()
				&& beforeText.decompile() == afterText.decompile()) {
			if (beforeText.workspace() == afterText.workspace() && beforeText.classState().equals(afterText.classState())
					&& (!text.decompile() || (beforeText.decompiler() == afterText.decompiler()
					&& beforeText.decompilerHash() == afterText.decompilerHash())))
				diffPreview.setInputs(beforeText.text(), afterText.text());
			else if (after)
				beforePreview.queuePreview();
			else
				afterPreview.queuePreview();
		}
	}

	private record PreviewText(Workspace workspace, JvmClassInfo original, List<JvmClassInfo> classState,
	                           boolean decompile, JvmDecompiler decompiler, int decompilerHash, String text) {}

	/**
	 * Shows the optional follow-up steps beside the preview when the bitwise pass is selected.
	 * The same parameter values are used by the transformer's settings editor and saved presets.
	 */
	private void refreshBitwiseOptions() {
		SelectedTransformer selected = selectedTransformers.stream()
				.filter(item -> item.descriptor().type() == BitwiseFoldingTransformer.class)
				.findFirst().orElse(null);
		bitwiseOptions.getChildren().clear();
		bitwiseOptions.setVisible(selected != null);
		bitwiseOptions.setManaged(selected != null);
		if (selected == null)
			return;

		CheckBox constantFolding = new CheckBox();
		constantFolding.textProperty().bind(Lang.getBinding("deobf." + BitwiseFoldingTransformer.KEY_CONSTANT_FOLDING));
		constantFolding.setSelected(Boolean.TRUE.equals(selected.parameterValues.get(BitwiseFoldingTransformer.KEY_CONSTANT_FOLDING)));
		constantFolding.disableProperty().bind(transformRunning);
		CheckBox repeatBitwise = new CheckBox();
		repeatBitwise.textProperty().bind(Lang.getBinding("deobf." + BitwiseFoldingTransformer.KEY_REPEAT_BITWISE));
		repeatBitwise.setSelected(Boolean.TRUE.equals(selected.parameterValues.get(BitwiseFoldingTransformer.KEY_REPEAT_BITWISE)));
		repeatBitwise.disableProperty().bind(constantFolding.selectedProperty().not().or(transformRunning));

		constantFolding.setOnAction(_ -> {
			selected.parameterValues.put(BitwiseFoldingTransformer.KEY_CONSTANT_FOLDING, constantFolding.isSelected());
			refreshTransformedPreview();
		});
		repeatBitwise.setOnAction(_ -> {
			selected.parameterValues.put(BitwiseFoldingTransformer.KEY_REPEAT_BITWISE, repeatBitwise.isSelected());
			refreshTransformedPreview();
		});
		bitwiseOptions.getChildren().addAll(constantFolding, repeatBitwise);
	}

	/**
	 * Builds the transformer tree from identifier categories.
	 *
	 * @param descriptors
	 * 		Transformer descriptors to place in the tree.
	 *
	 * @return Root tree item with category nodes expanded.
	 */
	@Nonnull
	private static TreeItem<TransformerTreeNode> buildTransformerTree(@Nonnull List<TransformerDescriptor> descriptors) {
		TreeItem<TransformerTreeNode> root = new TreeItem<>(new TransformerTreeNode("", null));
		for (TransformerDescriptor descriptor : descriptors) {
			TreeItem<TransformerTreeNode> parent = root;
			String[] segments = descriptor.identifier().split("\\.");

			// Create category nodes for every identifier segment except the transformer name.
			StringBuilder categoryPath = new StringBuilder();
			for (int i = 0; i < segments.length - 1; i++) {
				if (!categoryPath.isEmpty())
					categoryPath.append('.');
				categoryPath.append(segments[i]);
				String category = Lang.get("deobf." + categoryPath);
				parent = getOrCreateTransformerChild(parent, new TransformerTreeNode(category, null));
			}

			// Keep the localized transformer name on the selectable leaf.
			parent.getChildren().add(new TreeItem<>(new TransformerTreeNode(descriptor.name(), descriptor)));
		}

		// Keep both categories and transformers deterministic despite registration order.
		sortTransformerTree(root);
		return root;
	}

	/**
	 * Finds or creates a category child beneath a parent.
	 *
	 * @param parent
	 * 		Parent tree item.
	 * @param value
	 * 		Category node to find or create.
	 */
	@Nonnull
	private static TreeItem<TransformerTreeNode> getOrCreateTransformerChild(@Nonnull TreeItem<TransformerTreeNode> parent,
	                                                                         @Nonnull TransformerTreeNode value) {
		for (TreeItem<TransformerTreeNode> child : parent.getChildren())
			if (value.equals(child.getValue()))
				return child;
		TreeItem<TransformerTreeNode> child = new TreeItem<>(value);
		parent.getChildren().add(child);
		return child;
	}

	/**
	 * Sorts a transformer tree and expands every category so available transformers are immediately visible.
	 *
	 * @param parent
	 * 		Parent tree item to sort children of.
	 */
	private static void sortTransformerTree(@Nonnull TreeItem<TransformerTreeNode> parent) {
		parent.getChildren().sort(Comparator.comparing(child -> child.getValue().name(), String.CASE_INSENSITIVE_ORDER));
		for (TreeItem<TransformerTreeNode> child : parent.getChildren()) {
			if (!child.isLeaf()) {
				child.setExpanded(true);
				sortTransformerTree(child);
			}
		}
	}

	/**
	 * Adds indented recommendation labels under a heading to the given content box.
	 *
	 * @param content
	 * 		Content box to append labels to.
	 * @param title
	 * 		Heading text for the recommendation group.
	 * @param recommendations
	 * 		Recommendation texts to display.
	 */
	private static void addRecommendationLabels(@Nonnull VBox content, @Nonnull String title,
	                                            @Nonnull List<String> recommendations) {
		if (recommendations.isEmpty())
			return;

		Label heading = new Label(title + ":");
		heading.setPadding(new Insets(0, 0, 0, 20));
		heading.getStyleClass().add(Styles.TEXT_SUBTLE);
		content.getChildren().add(heading);

		for (String recommendation : recommendations) {
			Label entry = new Label("- " + recommendation);
			entry.setPadding(new Insets(0, 0, 0, 36));
			entry.getStyleClass().add(Styles.TEXT_SUBTLE);
			content.getChildren().add(entry);
		}
	}

	/**
	 * Builds the progress overlay shown while transformations are running.
	 */
	private void setupProgressModal() {
		ModalPane modal = new ModalPane();
		modal.setPersistent(true);  // Prevent escape key from closing the dialog while transforming.
		modal.setAlignment(Pos.CENTER);

		// Show or hide the overlay as feedback arrives from the running transformation.
		transformFeedback.addListener((ob, oldFeedback, newFeedback) -> FxThreadUtil.run(() -> {
			// The 'apply' button is configured to run asynchronously, so this callback is not on the FX thread.
			// This is why we have the wrapping run call above.
			if (newFeedback != null) {
				// Basic progress bar + labels to display the active transformer and pass progress.
				Button cancel = new ActionButton(CarbonIcons.CLOSE, Lang.getBinding("dialog.cancel"), newFeedback::cancel).once();
				Label transformerLabel = new Label(Lang.get("deobf.progress.preparing"));
				transformerLabel.getStyleClass().add(Styles.TEXT_SUBTLE);
				transformerLabel.setMaxWidth(360);
				Label label = new Label();
				label.setMinWidth(220);
				ProgressBar progressBar = new ProgressBar(ProgressBar.INDETERMINATE_PROGRESS);
				progressBar.setMinWidth(340);

				// Manually sizing the controls above is easier than messing with auto-sizing.
				// I've tried various approaches with the GridPane, and it refuses to expand the progress bar properly.
				GridPane content = new GridPane();
				content.getStyleClass().addAll(Styles.BORDER_DEFAULT, Styles.BG_DEFAULT);
				content.setAlignment(Pos.CENTER);
				content.setPadding(new Insets(20));
				content.setHgap(10);
				content.setVgap(10);
				content.add(progressBar, 0, 0, 2, 1);
				content.add(transformerLabel, 0, 1, 2, 1);
				content.add(label, 0, 2);
				content.add(cancel, 1, 2);
				content.setMinSize(400, 120);

				// Attach an observer that throttles progress updates to the UI thread.
				newFeedback.observer = new FullFeedback.FeedbackObserver() {
					long lastUpdate = 0;

					@Override
					public synchronized void update(boolean immediate) {
						long now = System.currentTimeMillis();
						if (immediate || now - lastUpdate > 100) {
							lastUpdate = now;
							FxThreadUtil.run(() -> {
								JvmClassTransformer settingUp = newFeedback.settingUp;
								if (settingUp != null) {
									progressBar.setProgress(ProgressBar.INDETERMINATE_PROGRESS);
									transformerLabel.setText(Lang.get("deobf.progress.setting-up")
											.formatted(transformerDisplayName(settingUp.getClass())));
									label.setText("");
									return;
								}
								ClassTransformer currentTransformer = newFeedback.currentTransformer;
								if (currentTransformer == null)
									return;
								int classes = newFeedback.classesVisited.size();
								int maxClasses = Math.max(1, newFeedback.maxClasses);
								int tIdx = Math.max(1, newFeedback.transformerIndex);
								int tTotal = Math.max(tIdx, newFeedback.totalTransformers);
								double passProgress = ((tIdx - 1) + Math.min(1.0, (double) classes / maxClasses)) / tTotal;
								progressBar.setProgress(passProgress);
								transformerLabel.setText("Transformer (" + tIdx + "/" + tTotal + "): "
										+ currentTransformer.identifier());
								label.setText("Pass " + newFeedback.currentPass + " \u00b7 " + classes + " / " + maxClasses);
							});
						}
					}
				};
				modal.show(new Group(content));
				newFeedback.observer.update(true);
			} else {
				// Detach the finished observer and hide the overlay.
				if (oldFeedback != null)
					oldFeedback.observer = null;
				modal.hide();
			}
		}));
		root.getChildren().add(modal);
	}

	/**
	 * Show stage 1.
	 */
	private void showStage1() {
		availableTree.refresh();
		stage1Pane.setVisible(true);
		stage1Pane.setManaged(true);
		stage2Pane.setVisible(false);
		stage2Pane.setManaged(false);
	}

	/**
	 * Show stage 2.
	 */
	private void showStage2() {
		stage1Pane.setVisible(false);
		stage1Pane.setManaged(false);
		stage2Pane.setVisible(true);
		stage2Pane.setManaged(true);
	}

	/**
	 * @param descriptor
	 * 		Transformer descriptor to look for.
	 *
	 * @return The matching selected transformer, or {@code null} if not selected.
	 */
	@Nullable
	private SelectedTransformer findSelected(@Nonnull TransformerDescriptor descriptor) {
		for (SelectedTransformer selected : selectedTransformers)
			if (selected.descriptor().type().equals(descriptor.type()))
				return selected;
		return null;
	}

	/**
	 * @param descriptor
	 * 		Transformer descriptor to add to the selection.
	 */
	private void select(@Nonnull TransformerDescriptor descriptor) {
		if (findSelected(descriptor) == null)
			selectedTransformers.add(new SelectedTransformer(descriptor, defaultParameterValues(descriptor)));
	}

	/**
	 * Enables every available transformer while retaining existing selections and their parameter values.
	 *
	 * @param recommended
	 * 		Whether to also apply the recommended execution order.
	 */
	private void selectAll(boolean recommended) {
		List<SelectedTransformer> all = new ArrayList<>(selectedTransformers);
		for (TransformerDescriptor descriptor : descriptors)
			if (findSelected(descriptor) == null)
				all.add(new SelectedTransformer(descriptor, defaultParameterValues(descriptor)));
		selectedTransformers.setAll(recommended ? recommendedOrder(all) : all);
	}

	/**
	 * @param descriptor
	 * 		Transformer descriptor to remove from the selection.
	 */
	private void deselect(@Nonnull TransformerDescriptor descriptor) {
		selectedTransformers.removeIf(selected -> selected.descriptor().type().equals(descriptor.type()));
	}

	/**
	 * @param descriptor
	 * 		Transformer descriptor to read parameter defaults from.
	 *
	 * @return Map of parameter keys to their default values.
	 */
	@Nonnull
	private static Map<String, Object> defaultParameterValues(@Nonnull TransformerDescriptor descriptor) {
		Map<String, Object> values = new HashMap<>();
		for (TransformationParameter<?> parameter : descriptor.parameters())
			values.put(parameter.key(), parameter.defaultValue());
		return values;
	}

	/**
	 * Opens a documentation popover for the given transformer.
	 *
	 * @param descriptor
	 * 		Transformer descriptor whose documentation to display.
	 * @param anchor
	 * 		Node to anchor the popover to.
	 */
	private void showTransformerInfo(@Nonnull TransformerDescriptor descriptor, @Nonnull Node anchor) {
		if (activeTransformerInfoPopover != null)
			activeTransformerInfoPopover.hide();

		List<Editor> editors = new ArrayList<>();
		Pane content = buildTransformerInfoContent(descriptor, editors);
		content.setMaxWidth(600);
		content.setMaxHeight(560);

		Popover popover = new Popover(content);
		popover.setArrowLocation(Popover.ArrowLocation.BOTTOM_RIGHT);
		popover.setAutoHide(true);
		popover.addEventFilter(WindowEvent.WINDOW_HIDDEN, event -> {
			for (Editor editor : editors)
				editor.close();
			if (activeTransformerInfoPopover == popover)
				activeTransformerInfoPopover = null;
		});
		activeTransformerInfoPopover = popover;
		popover.show(anchor);
	}

	/**
	 * Builds the documentation content for a transformer.
	 *
	 * @param descriptor
	 * 		Transformer descriptor whose documentation to display.
	 * @param editors
	 * 		List to populate with example editors for cleanup when the popover closes.
	 *
	 * @return Documentation content node.
	 */
	@Nonnull
	private Pane buildTransformerInfoContent(@Nonnull TransformerDescriptor descriptor, @Nonnull List<Editor> editors) {
		VBox content = new VBox(8);
		content.setPadding(new Insets(10));
		content.setMaxWidth(Double.MAX_VALUE);

		Label name = new Label(descriptor.name());
		name.getStyleClass().add(Styles.TITLE_4);
		String descriptionKey = descriptor.instance().descriptionKey();
		String descriptionText = Lang.has(descriptionKey) ? Lang.get(descriptionKey) : Lang.get("deobf.info.missing");
		Label description = new Label(descriptionText);
		description.setWrapText(true);
		description.setMaxWidth(Double.MAX_VALUE);
		content.getChildren().addAll(name, description);

		String beforeExample = descriptor.instance().beforeExample();
		if (beforeExample != null && !beforeExample.isBlank()) {
			content.getChildren().add(new BoundLabel(Lang.getBinding("deobf.info.before")));
			Editor editor = buildJavaEditor(beforeExample);
			editors.add(editor);
			content.getChildren().add(editor);
		}

		String afterExample = descriptor.instance().afterExample();
		if (afterExample != null && !afterExample.isBlank()) {
			content.getChildren().add(new BoundLabel(Lang.getBinding("deobf.info.after")));
			Editor editor = buildJavaEditor(afterExample);
			editors.add(editor);
			content.getChildren().add(editor);
		}

		return content;
	}

	/**
	 * @param code
	 * 		Java code to display in the editor.
	 *
	 * @return Read-only Java editor.
	 */
	@Nonnull
	private Editor buildJavaEditor(@Nonnull String code) {
		Editor editor = new Editor();
		editor.setText(code);
		editor.getCodeArea().setEditable(false);
		languageAssociation.configureEditorSyntax("java", editor);
		editor.setPrefHeight(140);
		editor.setPrefWidth(500);
		editor.getStyleClass().add(Styles.BORDER_DEFAULT);
		return editor;
	}

	/**
	 * Opens a parameter editor popover for the given transformer, anchored to the given node.
	 *
	 * @param descriptor
	 * 		Transformer descriptor whose parameters to edit.
	 * @param anchor
	 * 		Node to anchor the popover to.
	 */
	private void showParameterEditor(@Nonnull TransformerDescriptor descriptor, @Nonnull Node anchor) {
		// Ignore requests for transformers that aren't selected.
		SelectedTransformer selected = findSelected(descriptor);
		if (selected == null)
			return;

		// Hide any previous popover before showing a new one.
		if (selected.popover != null)
			selected.popover.hide();
		selected.popover = new Popover(buildParameterContent(selected, anchor));
		selected.popover.setArrowLocation(Popover.ArrowLocation.BOTTOM_RIGHT);
		selected.popover.show(anchor);
	}

	/**
	 * @param selected
	 * 		Selected transformer to build the editor for.
	 * @param anchor
	 * 		Anchor node for the parameter editor popover.
	 *
	 * @return Parameter editor content node.
	 */
	@Nonnull
	private Node buildParameterContent(@Nonnull SelectedTransformer selected, @Nonnull Node anchor) {
		VBox box = new VBox(8);
		box.setPadding(new Insets(10));
		box.setMinWidth(260);

		BoundLabel title = new BoundLabel(Lang.getBinding("deobf.params"));
		title.getStyleClass().add(Styles.TITLE_4);
		box.getChildren().add(title);

		// Build an editor row for each parameter definition.
		for (TransformationParameter<?> parameter : selected.descriptor().parameters()) {
			ConfigContainer container = parameterContainer(parameter.translationKey());
			ConfigValue<Object> value = parameterValue(parameter, selected);
			ConfigComponentFactory<Object> factory = configComponentManager.getFactory(container, value);
			Node editor = factory.create(container, value);

			// Standalone editors render without a separate label.
			if (factory.isStandAlone()) {
				box.getChildren().add(editor);
			} else {
				Label label = new BoundLabel(Lang.getBinding(parameter.translationKey()));
				box.getChildren().addAll(label, editor);
			}
		}

		// Reset restores defaults and refreshes previews since editor observables are bypassed.
		Button reset = new ActionButton(CarbonIcons.RESET, Lang.getBinding("deobf.reset-params"), () -> {
			selected.parameterValues.clear();
			selected.parameterValues.putAll(defaultParameterValues(selected.descriptor()));
			refreshBitwiseOptions();

			// Resetting bypasses the editor's observable values, so refresh explicitly.
			refreshTransformedPreview();
			showParameterEditor(selected.descriptor(), anchor);
		});
		HBox resetRow = new HBox(reset);
		resetRow.setAlignment(Pos.CENTER_RIGHT);
		box.getChildren().add(resetRow);
		return box;
	}

	/**
	 * @param translationKey
	 * 		Translation key of the parameter the container is for.
	 *
	 * @return Config container scoped to the parameter translation key.
	 */
	@Nonnull
	private static ConfigContainer parameterContainer(@Nonnull String translationKey) {
		return new BasicConfigContainer(ConfigGroups.SERVICE_UI, "deobfuscation-parameter") {
			@Override
			public String getScopedId(ConfigValue<?> value) {
				return translationKey;
			}
		};
	}

	/**
	 * @param parameter
	 * 		Parameter definition to build a value for.
	 * @param selected
	 * 		Selected transformer holding the parameter values.
	 * @param <T>
	 * 		Parameter value type.
	 *
	 * @return Config value backed by the selection's parameter values.
	 */
	@Nonnull
	@SuppressWarnings("unchecked")
	private <T> ConfigValue<T> parameterValue(@Nonnull TransformationParameter<?> parameter,
	                                          @Nonnull SelectedTransformer selected) {
		ObservableObject<T> observable = new ObservableObject<>((T) selected.parameterValues.get(parameter.key()));
		observable.addChangeListener((ob, old, cur) -> {
			// Propagate editor changes into the selection.
			selected.parameterValues.put(parameter.key(), cur);
			refreshBitwiseOptions();

			// Parameter changes affect the transformed preview just like scope changes do.
			refreshTransformedPreview();
		});
		return new BasicConfigValue<>(parameter.key(), (Class<T>) parameter.type(), observable);
	}

	/**
	 * Sorts the selected transformers by the recommended execution order.
	 */
	private void sortRecommended() {
		selectedTransformers.setAll(recommendedOrder(selectedTransformers));
	}

	/**
	 * @param selection
	 * 		Selected transformers to order.
	 *
	 * @return Selection in recommended order, retaining parameter values.
	 */
	@Nonnull
	private static List<SelectedTransformer> recommendedOrder(@Nonnull List<SelectedTransformer> selection) {
		// Rebuild the selection in recommended order, keeping each transformer's parameter values.
		List<ClassTransformer> instances = selection.stream()
				.map(selected -> selected.descriptor().instance())
				.map(ClassTransformer.class::cast)
				.collect(Collectors.toList());
		List<ClassTransformer> sorted = TransformationApplier.sortRecommended(instances);
		Map<Class<? extends ClassTransformer>, SelectedTransformer> byType = selection.stream()
				.collect(Collectors.toMap(selected -> selected.descriptor().type(), selected -> selected));
		return sorted.stream().map(t -> byType.get(t.getClass())).toList();
	}

	/**
	 * @param selected
	 * 		Selected transformer to check recommendations for.
	 *
	 * @return Names of recommended predecessors missing from the selection or ordered after this transformer.
	 */
	@Nonnull
	private List<String> findMissingPredecessors(@Nonnull SelectedTransformer selected) {
		int selectedIndex = selectedTransformers.indexOf(selected);
		List<Class<? extends JvmClassTransformer>> selectedTypes = selectedTransformers.stream()
				.map(s -> s.descriptor().type())
				.collect(Collectors.toList());
		JvmClassTransformer transformer = selected.descriptor().instance();
		return transformer.recommendedPredecessors().stream()
				.filter(type -> {
					int index = selectedTypes.indexOf(type);
					return index < 0 || index > selectedIndex;
				})
				.map(this::transformerDisplayName)
				.toList();
	}

	/**
	 * @param selected
	 * 		Selected transformer to check recommendations for.
	 *
	 * @return Names of recommended successors missing from the selection or ordered before this transformer.
	 */
	@Nonnull
	private List<String> findMissingSuccessors(@Nonnull SelectedTransformer selected) {
		int selectedIndex = selectedTransformers.indexOf(selected);
		List<Class<? extends JvmClassTransformer>> selectedTypes = selectedTransformers.stream()
				.map(s -> s.descriptor().type())
				.collect(Collectors.toList());
		JvmClassTransformer transformer = selected.descriptor().instance();
		return transformer.recommendedSuccessors().stream()
				.filter(type -> {
					int index = selectedTypes.indexOf(type);
					return index < 0 || index < selectedIndex;
				})
				.map(this::transformerDisplayName)
				.toList();
	}

	/**
	 * @param type
	 * 		Transformer type to look up.
	 *
	 * @return Display name of the transformer, or its simple class name if unknown.
	 */
	@Nonnull
	private String transformerDisplayName(@Nonnull Class<? extends ClassTransformer> type) {
		for (TransformerDescriptor descriptor : descriptors)
			if (descriptor.type().equals(type))
				return descriptor.name();
		return type.getSimpleName();
	}

	/**
	 * @param type
	 * 		Transformer type to look up.
	 *
	 * @return The descriptor's transformer instance, or {@code null} if unknown.
	 */
	@Nullable
	private ClassTransformer descriptorInstance(@Nonnull Class<? extends ClassTransformer> type) {
		for (TransformerDescriptor descriptor : descriptors)
			if (descriptor.type().equals(type))
				return descriptor.instance();
		return null;
	}

	/**
	 * @return Transformer types of the current selection, in order.
	 */
	@Nonnull
	private List<Class<? extends JvmClassTransformer>> transformerTypes() {
		List<Class<? extends JvmClassTransformer>> types = new ArrayList<>(selectedTransformers.size());
		for (SelectedTransformer selected : selectedTransformers)
			types.add(selected.descriptor().type());
		return types;
	}

	/**
	 * @return Parameters aggregating every selected transformer's values.
	 *
	 * @throws TransformationException
	 * 		When a parameter key is duplicated across the selection.
	 */
	@Nonnull
	private TransformationParameters buildParameters() throws TransformationException {
		// Aggregate values, rejecting duplicate keys since they'd silently overwrite.
		Map<String, Object> values = new HashMap<>();
		for (SelectedTransformer selected : selectedTransformers) {
			for (TransformationParameter<?> parameter : selected.descriptor().parameters()) {
				String key = parameter.key();
				if (values.containsKey(key))
					throw new TransformationException("Duplicate transformer parameter key: " + key);
				values.put(key, selected.parameterValues.get(key));
			}
		}
		return new TransformationParameters(values);
	}

	/**
	 * @param text
	 * 		Comma-separated prefixes, or {@code null}.
	 *
	 * @return Trimmed non-empty prefix list.
	 */
	@Nonnull
	private List<String> parsePrefixes(@Nullable String text) {
		if (text == null || text.isBlank())
			return List.of();
		return Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
	}

	/**
	 * @param cls
	 * 		Class to check.
	 *
	 * @return {@code true} if the class is within the configured package scope.
	 */
	private boolean isClassInScope(@Nonnull ClassInfo cls) {
		return isClassInScope(cls, scopeMode.get(), parsePrefixes(packagePrefixes.get()));
	}

	private static boolean isClassInScope(@Nonnull ClassInfo cls, @Nonnull TransformationPreset.ScopeMode mode,
	                                      @Nonnull List<String> prefixes) {
		// Treat the default package as empty so prefix checks still apply.
		String pkg = cls.getPackageName();
		if (pkg == null)
			pkg = "";
		return switch (mode) {
			case NONE -> true;
			case BLACKLIST -> !startsWithAny(pkg, prefixes);
			case WHITELIST -> prefixes.isEmpty() || startsWithAny(pkg, prefixes);
		};
	}

	/**
	 * @return Scope predicate including collection transformers and in-scope classes.
	 */
	@Nonnull
	private BiPredicate<ClassTransformer, ClassInfo> fullScope() {
		return (transformer, cls) -> transformer instanceof CollectionTransformer || isClassInScope(cls);
	}

	/**
	 * @param target
	 * 		Previewed class.
	 *
	 * @return Scope predicate including collection transformers, the target class, and its inner classes.
	 */
	@Nonnull
	private static BiPredicate<ClassTransformer, ClassInfo> previewScope(@Nonnull ClassInfo target,
	                                                                  @Nonnull TransformationPreset.ScopeMode mode,
	                                                                  @Nonnull List<String> prefixes) {
		// We include the inner classes because those will show up in the decompilation output,
		// and having random parts of the output not transformed looks bad.
		return (transformer, cls) -> transformer instanceof CollectionTransformer
				|| (isClassInScope(cls, mode, prefixes)
				&& (cls.getName().equals(target.getName()) || cls.isInnerClassOf(target.getName())));
	}

	/**
	 * Prompts for a preset name and saves the current profile.
	 */
	private void savePreset() {
		NamePopup popup = new NamePopup(name -> {
			try {
				TransformationPreset preset = buildPreset();
				presetManager.putPreset(name, preset);
			} catch (IllegalArgumentException ex) {
				logger.error("Failed to save deobfuscation preset", ex);
				ErrorDialogs.show(Lang.get("deobf.error.preset.title"), Lang.get("deobf.error.preset.header"),
						Lang.get("deobf.error.preset.content"), ex);
			}
		});
		popup.titleProperty().bind(Lang.getBinding("deobf.preset.save-title"));
		popup.show();
	}

	/**
	 * @return Preset snapshot of the current profile.
	 */
	@Nonnull
	private TransformationPreset buildPreset() {
		List<TransformerPreset> transformerPresets = selectedTransformers.stream()
				.map(selected -> new TransformerPreset(selected.descriptor().type().getName(), new HashMap<>(selected.parameterValues)))
				.toList();
		return new TransformationPreset(transformerPresets, maxPasses.get(), dropFaultyClasses.get(),
				scopeMode.get(), parsePrefixes(packagePrefixes.get()), previewOnly.get());
	}

	/**
	 * Loads and applies the given preset to the current workspace.
	 * <p>
	 * Notifies the user of any missing transformers or invalid preset values,
	 * and aborts without mutating any window state.
	 *
	 * @param preset
	 * 		Preset to apply.
	 */
	public void applyPreset(@Nonnull TransformationPreset preset) {
		// Index descriptors by transformer type name for preset resolution.
		Map<String, TransformerDescriptor> descriptorByName = new HashMap<>();
		for (TransformerDescriptor descriptor : descriptors)
			descriptorByName.put(descriptor.type().getName(), descriptor);

		// Resolve every preset entry, collecting any unavailable transformers.
		List<String> missing = new ArrayList<>();
		List<SelectedTransformer> resolved = new ArrayList<>();
		for (TransformerPreset transformerPreset : preset.transformers()) {
			TransformerDescriptor descriptor = descriptorByName.get(transformerPreset.transformerClassName());
			if (descriptor == null) {
				missing.add(transformerPreset.transformerClassName());
				continue;
			}
			Map<String, Object> values = mapValues(descriptor, transformerPreset.parameters());
			resolved.add(new SelectedTransformer(descriptor, values));
		}

		// Abort when any referenced transformer is unavailable.
		//
		// Generally this shouldn't occur since I don't really foresee me removing transformers,
		// but moreso if there are plugins that define transformers that aren't present in this run.
		if (!missing.isEmpty()) {
			TransformationException error = new TransformationException("Preset references unavailable transformers: " + String.join(", ", missing));
			showExecutionError(error);
			return;
		}

		// Validate the resolved profile before mutating any window state.
		try {
			validatePreset(resolved, preset.maxPasses());
		} catch (TransformationException error) {
			showExecutionError(error);
			return;
		}

		// Apply the profile and jump to the preview stage.
		updatingProfile = true;
		try {
			selectedTransformers.setAll(resolved);
			maxPasses.set(preset.maxPasses());
			dropFaultyClasses.set(preset.dropFaultyClasses());
			previewOnly.set(preset.previewOnly());
			scopeMode.set(preset.scopeMode());
			packagePrefixes.set(String.join(", ", preset.packagePrefixes()));
		} finally {
			updatingProfile = false;
		}
		refreshTransformedPreview();
		showStage2();
	}

	/**
	 * @param resolved
	 * 		Resolved preset transformers.
	 * @param presetMaxPasses
	 * 		Max passes value from the preset.
	 *
	 * @throws TransformationException
	 * 		When the max passes are out of range, or transformers or parameter keys are duplicated.
	 */
	private static void validatePreset(@Nonnull List<SelectedTransformer> resolved, int presetMaxPasses)
			throws TransformationException {
		if (presetMaxPasses < 1 || presetMaxPasses > MAX_PASSES)
			throw new TransformationException("Preset max passes must be between 1 and " + MAX_PASSES);

		// Reject duplicate transformers or parameter keys.
		Set<Class<? extends JvmClassTransformer>> transformerTypes = new HashSet<>();
		Set<String> parameterKeys = new HashSet<>();
		for (SelectedTransformer selected : resolved) {
			if (!transformerTypes.add(selected.descriptor().type()))
				throw new TransformationException("Preset contains duplicate transformer: " + selected.descriptor().type().getName());
			for (TransformationParameter<?> parameter : selected.descriptor().parameters())
				if (!parameterKeys.add(parameter.key()))
					throw new TransformationException("Duplicate transformer parameter key: " + parameter.key());
		}
	}

	/**
	 * @param descriptor
	 * 		Transformer descriptor the values belong to.
	 * @param savedValues
	 * 		Parameter values loaded from the preset.
	 *
	 * @return Values mapped to the descriptor's parameter types.
	 */
	@Nonnull
	private static Map<String, Object> mapValues(@Nonnull TransformerDescriptor descriptor,
	                                             @Nonnull Map<String, Object> savedValues) {
		Map<String, Object> values = TransformationPresetManager.mapParameters(descriptor.parameters(), savedValues);
		for (String key : savedValues.keySet()) {
			boolean known = descriptor.parameters().stream().anyMatch(p -> p.key().equals(key));
			if (!known)
				logger.warn("Ignoring unknown transformer parameter '{}' for '{}'", key, descriptor.type().getName());
		}
		return values;
	}

	/**
	 * @param error
	 * 		Error to log and display.
	 */
	private void showExecutionError(@Nonnull Throwable error) {
		logger.error("Failed applying deobfuscation transformations", error);
		ErrorDialogs.show(Lang.get("deobf.error.apply.title"),
				Lang.get("deobf.error.apply.header"),
				Lang.get("deobf.error.apply.content"), error);
	}

	/**
	 * Opens a class picker and refreshes both preview editors with the selection.
	 */
	private void pickPreviewClass() {
		new ClassSelectionPopup(actions, configurationService, explorerConfig, workspaceManager.getCurrent(),
				path -> setPreviewClass(path.getValue())).showAndWait();
	}

	/**
	 * Sets the class shown by both preview editors and refreshes their contents.
	 *
	 * @param selection
	 * 		Class selected for preview.
	 */
	void setPreviewClass(@Nonnull ClassInfo selection) {
		previewClass.set(selection);
		beforePreview.setClassInfo(selection);
		afterPreview.setClassInfo(selection);
		beforePreview.updatePreview();
		afterPreview.updatePreview();
	}

	/**
	 * Applies the current profile to the workspace and closes the window on success.
	 */
	private void applyToWorkspace() {
		// Keep the commit path unavailable while the profile is configured for preview only.
		if (previewOnly.get())
			return;

		// Skip if no workspace is open.
		TransformationApplier applier = transformationApplierService.newApplierForCurrentWorkspace();
		if (applier == null) {
			showExecutionError(new TransformationException("No workspace is open"));
			return;
		}

		// Run the pipeline with progress feedback, applying results unless cancelled.
		try {
			List<Class<? extends JvmClassTransformer>> types = transformerTypes();
			TransformationParameters parameters = buildParameters();
			FullFeedback feedback = new FullFeedback(types.size());
			transformRunning.set(true);
			transformFeedback.set(feedback);
			applier.setMaxPasses(maxPasses.get());
			applier.setDropFaultyClasses(dropFaultyClasses.get());
			JvmTransformResult result = applier.transformJvm(types, parameters, feedback);
			if (!feedback.hasRequestedCancellation()) {
				result.apply();
				FxThreadUtil.run(this::hide);
			}
		} catch (TransformationException e) {
			showExecutionError(e);
		} finally {
			// Always clear running state and feedback, even on failure.
			transformRunning.set(false);
			transformFeedback.set(null);
		}
	}

	/**
	 * Preview pane capable of disassembly/decompilation for both before and after states.
	 */
	private class TransformPreview extends BorderPane {
		private final ExecutorService deobfuscationExecutor = ThreadPoolFactory.newSingleThreadExecutor("deobfuscation-preview");
		private final Batch deobfuscationBatch = ThreadUtil.batch(deobfuscationExecutor);
		private final AtomicInteger previewGeneration = new AtomicInteger();
		private final AtomicInteger profileVersion = new AtomicInteger();
		private volatile boolean closed;
		private final boolean andApply;
		private final Editor editorDecompile;
		private final Editor editorAssembly;
		private final Label status = new Label();
		private ClassInfo classInfo;

		// Accessed only by this pane's serial worker. Retain one profile and at most two rendered texts.
		private int cachedVersion = -1;
		private Workspace cachedWorkspace;
		private JvmClassInfo cachedOriginal;
		private List<JvmClassInfo> cachedClassState;
		private JvmClassInfo cachedProcessed;
		private Workspace cachedRenderWorkspace;
		private boolean cachedChanged;
		private String cachedSource;
		private String cachedAssembly;
		private JvmDecompiler cachedDecompiler;
		private int cachedDecompilerHash;

		private TransformPreview(@Nonnull FileTypeSyntaxAssociationService languageAssociation,
		                         @Nonnull TextConfig textConfig,
		                         @Nonnull Instance<SearchBar> searchBarProvider,
		                         boolean andApply) {
			this.andApply = andApply;
			if (andApply) {
				status.setId("deobfuscation-preview-status");
				status.setWrapText(true);
				status.setPadding(new Insets(8));
				setBottom(status);
			}
			editorDecompile = new Editor();
			if (textConfig.doHighlightWord())
				editorDecompile.setSelectedWordHighlighting(new SelectedWordHighlighting());
			if (textConfig.doTrackBrackets())
				editorDecompile.setSelectedBracketTracking(new SelectedBracketTracking());
			editorDecompile.getRootLineGraphicFactory().addDefaultCodeGraphicFactories();
			editorDecompile.getCodeArea().setEditable(false);
			languageAssociation.configureEditorSyntax("java", editorDecompile);

			editorAssembly = new Editor();
			editorAssembly.getCodeArea().getStylesheets().add(LanguageStylesheets.getJasmStylesheet());
			editorAssembly.getRootLineGraphicFactory().addDefaultCodeGraphicFactories();
			if (textConfig.doHighlightWord())
				editorAssembly.setSelectedWordHighlighting(new SelectedWordHighlighting());
			if (textConfig.doTrackBrackets())
				editorAssembly.setSelectedBracketTracking(new SelectedBracketTracking());
			editorAssembly.getCodeArea().setEditable(false);
			languageAssociation.configureEditorSyntax("jasm", editorAssembly);
			searchBarProvider.get().install(editorDecompile);
			searchBarProvider.get().install(editorAssembly);
			setCenter(editorDecompile);
			updatePreview();
		}

		public void setClassInfo(@Nonnull ClassInfo classInfo) {
			this.classInfo = classInfo;
		}

		public void togglePreviewMode() {
			setCenter(isDecompilePreview() ? editorAssembly : editorDecompile);
			queuePreview();
		}

		public boolean isDecompilePreview() {
			return getCenter() == editorDecompile;
		}

		/** Invalidate immediately, including while waiting for the package-field debounce. */
		private void invalidate() {
			profileVersion.incrementAndGet();
			previewGeneration.incrementAndGet();
			clearDiff(andApply);
		}

		private void updatePreview() {
			if (closed)
				return;
			invalidate();
			queuePreview();
		}

		/** Capture UI state before submitting work; workers never read JavaFX profile properties. */
		private synchronized void queuePreview() {
			if (closed)
				return;
			int generation = previewGeneration.incrementAndGet();
			clearDiff(andApply);
			if (classInfo == null) {
				activeEditor().setText("// " + Lang.get("deobf.preview.noselection"));
				return;
			}
			if (andApply)
				status.textProperty().bind(Lang.getBinding("deobf.preview.loading"));
			try {
				Workspace workspace = workspaceManager.getCurrent();
				if (workspace == null)
					throw new TransformationException("No workspace is open");
				ClassPathNode current = workspace.findClass(classInfo.getName());
				JvmClassInfo original = (current == null ? classInfo : current.getValue()).asJvmClass();
				// Supporting and embedded classes can affect field collection and decompilation too.
				List<JvmClassInfo> classState = workspace.getAllResources(false).stream()
						.flatMap(resource -> resource.jvmAllClassBundleStreamRecursive())
						.flatMap(bundle -> bundle.values().stream()).toList();
				JvmDecompiler decompiler = decompilerManager.getTargetJvmDecompiler();
				PreviewRequest request = new PreviewRequest(workspace, original, classState, generation,
						profileVersion.get(), isDecompilePreview(),
						andApply ? List.copyOf(transformerTypes()) : List.of(),
						andApply ? buildParameters() : TransformationParameters.empty(), maxPasses.get(),
						dropFaultyClasses.get(), scopeMode.get(), parsePrefixes(packagePrefixes.get()), decompiler,
						decompiler == null ? 0 : decompiler.getConfig().getHash());
				deobfuscationBatch.add(() -> {
					synchronized (TransformPreview.this) {
						if (closed || generation != previewGeneration.get())
							return;
						deobfuscationBatch.clear();
					}
					render(request);
				});
				deobfuscationBatch.executeNewest();
			} catch (Exception error) {
				showPreviewFailure(error);
			}
		}

		private Editor activeEditor() {
			return isDecompilePreview() ? editorDecompile : editorAssembly;
		}

		private void render(PreviewRequest request) {
			if (obsoleteProfile(request))
				return;
			try {
				if (request.version() != cachedVersion || request.workspace() != cachedWorkspace
						|| request.original() != cachedOriginal || !request.classState().equals(cachedClassState)) {
					cachedProcessed = null;
					cachedSource = null;
					cachedAssembly = null;
					cachedVersion = request.version();
					cachedWorkspace = request.workspace();
					cachedOriginal = request.original();
					cachedClassState = request.classState();
					cachedRenderWorkspace = request.workspace();
					cachedChanged = false;
				}
				if (cachedProcessed == null) {
					JvmClassInfo processed = request.original();
					if (andApply) {
						TransformationApplier applier = transformationApplierService.newApplier(request.workspace());
						applier.setMaxPasses(request.maxPasses());
						applier.setDropFaultyClasses(request.dropFaulty());
						TransformationFeedback feedback = new PreviewFeedback(request.original(), request.scopeMode(),
								request.prefixes(), () -> obsoleteProfile(request));
						JvmTransformResult result = applier.transformJvm(request.types(), request.parameters(), feedback);
						if (obsoleteProfile(request))
							return;
						Map<String, JvmClassInfo> originals = new HashMap<>();
						request.classState().forEach(info -> originals.putIfAbsent(info.getName(), info));
						cachedChanged = result.getTransformedClasses().values().stream().anyMatch(info -> {
							JvmClassInfo original = originals.get(info.getName());
							return original == null || !Arrays.equals(original.getBytecode(), info.getBytecode());
						});
						for (var failure : result.getTransformerFailures().entrySet()) {
							for (var transformerFailure : failure.getValue().entrySet()) {
								throw new TransformationException("Transformer '" + transformerFailure.getKey().getSimpleName()
										+ "' failed on '" + failure.getKey().getValue().getName() + "'", transformerFailure.getValue());
							}
						}
						for (JvmClassInfo resultClass : result.getTransformedClasses().values()) {
							if (resultClass.getName().equals(request.original().getName())) {
								processed = resultClass;
								break;
							}
						}
						// Decompilers resolve nested classes and other dependencies through the workspace.
						// Put every transformed class ahead of the originals without committing the result.
						if (result.getTransformedClasses().values().stream()
								.anyMatch(info -> !info.getName().equals(request.original().getName()))) {
							BasicJvmClassBundle previewBundle = new BasicJvmClassBundle();
							result.getTransformedClasses().values().forEach(previewBundle::put);
							// Even an unchanged outer class needs its own cache when its inner classes change.
							processed = processed.toJvmClassBuilder().build();
							previewBundle.put(processed);
							cachedRenderWorkspace = new BasicWorkspace(new WorkspaceResourceBuilder()
									.withJvmClassBundle(previewBundle).build(), request.workspace().getAllResources(true), false);
						}
					}
					cachedProcessed = processed;
				}
				if (obsoleteRender(request))
					return;
				String text = request.decompile() ? cachedSource : cachedAssembly;
				if (request.decompile() && (request.decompiler() != cachedDecompiler || request.decompilerHash() != cachedDecompilerHash))
					text = null;
				if (text == null) {
					if (request.decompile()) {
						// Wait on our own worker so rapidly changing settings cannot flood the decompiler pool.
						var result = (request.decompiler() == null ?
								decompilerManager.decompile(cachedRenderWorkspace, cachedProcessed) :
								decompilerManager.decompile(request.decompiler(), cachedRenderWorkspace, cachedProcessed)).get();
						text = result.getText();
						if (text == null || result.getException() != null)
							throw new IllegalStateException("Could not decompile preview", result.getException());
						cachedSource = text;
						cachedDecompiler = request.decompiler();
						cachedDecompilerHash = request.decompilerHash();
					} else {
						text = disassemble(request, cachedProcessed);
						cachedAssembly = text;
					}
				}
				String rendered = text;
				boolean changed = cachedChanged;
				Platform.runLater(() -> {
					if (obsoleteRender(request))
						return;
					activeEditor().setText(rendered);
					if (andApply)
						status.textProperty().bind(Lang.getBinding(changed ? "deobf.preview.changed" : "deobf.preview.unchanged"));
					publishPreview(andApply, new PreviewText(request.workspace(), request.original(), request.classState(),
							request.decompile(), request.decompiler(), request.decompilerHash(), rendered));
				});
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			} catch (Exception error) {
				Throwable cause = error instanceof ExecutionException && error.getCause() != null ? error.getCause() : error;
				Platform.runLater(() -> {
					if (!obsoleteRender(request))
						showPreviewFailure(cause);
				});
			}
		}

		private String disassemble(PreviewRequest request, JvmClassInfo processed) {
			ClassPathNode path = request.workspace().findClass(request.original().getName());
			if (path == null)
				throw new IllegalStateException("Preview class is no longer in the workspace");
			path = Objects.requireNonNull(path.getParent()).child(processed);
			JvmAssemblerPipeline pipeline = assemblerPipelineManager.newJvmAssemblerPipeline(request.workspace());
			String[] text = new String[1];
			pipeline.disassemble(path)
					.onSuccess(value -> text[0] = value)
					.onPartial(partial -> { throw new IllegalStateException(partial.diagnostics().toString()); })
					.onFailure(failure -> { throw new IllegalStateException(failure.diagnostics().toString()); });
			return Objects.requireNonNull(text[0], "No preview disassembly was generated");
		}

		private boolean obsoleteProfile(PreviewRequest request) {
			return closed || request.version() != profileVersion.get() || workspaceManager.getCurrent() != request.workspace();
		}

		private boolean obsoleteRender(PreviewRequest request) {
			return obsoleteProfile(request) || request.generation() != previewGeneration.get();
		}

		private void showPreviewFailure(@Nonnull Throwable error) {
			logger.warn("Could not generate deobfuscation preview", error);
			if (andApply)
				status.textProperty().bind(Lang.getBinding("deobf.preview.failed"));
			String text = "// Failed to transform: " + error.getMessage() + "\n"
					+ "// " + StringUtil.traceToString(error).replace("\n", "\n// ");
			editorAssembly.setText(text);
			editorDecompile.setText("/*\n" + text + "\n*/");
			clearDiff(andApply);
			diffPreview.clear("deobf.diff.unavailable");
		}

		private void close() {
			closed = true;
			profileVersion.incrementAndGet();
			previewGeneration.incrementAndGet();
			deobfuscationBatch.clear();
			deobfuscationExecutor.shutdownNow();
			editorDecompile.close();
			editorAssembly.close();
		}
	}

	/** Immutable input for one background preview build. */
	private record PreviewRequest(Workspace workspace, JvmClassInfo original, List<JvmClassInfo> classState,
	                              int generation, int version, boolean decompile,
	                              List<Class<? extends JvmClassTransformer>> types, TransformationParameters parameters,
	                              int maxPasses, boolean dropFaulty, TransformationPreset.ScopeMode scopeMode,
	                              List<String> prefixes, JvmDecompiler decompiler, int decompilerHash) {}

	/**
	 * Transformation feedback that tracks all classes transformed for progress reporting.
	 */
	private class FullFeedback extends CancellableTransformationFeedback {
		private final Set<ClassBundle<?>> targetBundles = Collections.newSetFromMap(new IdentityHashMap<>());
		private final Set<String> classesVisited = Collections.newSetFromMap(new ConcurrentHashMap<>());
		private final BiPredicate<ClassTransformer, ClassInfo> scope = fullScope();
		private final int totalTransformers;
		private ClassTransformer currentTransformer;
		private int transformerIndex;
		private int currentPass;
		private int maxClasses;
		private volatile JvmClassTransformer settingUp;
		private volatile FeedbackObserver observer;

		private FullFeedback(int totalTransformers) {
			this.totalTransformers = Math.max(1, totalTransformers);
		}

		@Override
		public void onTransformerSetup(@Nonnull JvmClassTransformer transformer) {
			settingUp = transformer;
			updateObserver(true);
		}

		@Override
		public boolean shouldTransform(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
		                               @Nonnull ClassBundle<?> bundle, @Nonnull ClassInfo classInfo,
		                               @Nonnull ClassTransformer transformer, int pass) {
			if (!scope.test(transformer, classInfo))
				return false;
			advancePhaseIfNeeded(transformer, pass);
			return true;
		}

		private void advancePhaseIfNeeded(@Nonnull ClassTransformer transformer, int pass) {
			synchronized (this) {
				if (currentPass != pass) {
					currentPass = pass;
					currentTransformer = null;
					transformerIndex = 0;
					classesVisited.clear();
				}
				if (currentTransformer != transformer) {
					currentTransformer = transformer;
					transformerIndex++;
					classesVisited.clear();
					settingUp = null;
					updateObserver(true);
				}
			}
		}

		@Override
		public void onTransformFailure(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
		                               @Nonnull ClassBundle<?> bundle, @Nonnull ClassInfo classInfo,
		                               @Nonnull ClassTransformer transformer, int pass,
		                               @Nullable Throwable error) {
			// TODO: In the UI we should show errors affecting classes grouped by transformer as they occur.
			//  - Mainly so that users can report bugs on specific transformers when they run into issues.
			onTransformed(workspace, resource, bundle, classInfo, transformer, pass);
		}

		@Override
		public void onTransformedWithoutWork(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
		                                     @Nonnull ClassBundle<?> bundle, @Nonnull ClassInfo classInfo,
		                                     @Nonnull ClassTransformer transformer, int pass) {
			onTransformed(workspace, resource, bundle, classInfo, transformer, pass);
		}

		@Override
		public void onTransformed(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
		                          @Nonnull ClassBundle<?> bundle, @Nonnull ClassInfo classInfo,
		                          @Nonnull ClassTransformer transformer, int pass) {
			// Reset per-pass and per-transformer tracking so progress doesn't stick at maxClasses/maxClasses after transformer #1.
			advancePhaseIfNeeded(transformer, pass);

			// Update max class count based on unique bundles seen.
			synchronized (targetBundles) {
				if (targetBundles.add(bundle))
					maxClasses += bundle.size();
			}

			// Track unique classes transformed this pass.
			classesVisited.add(classInfo.getName());

			// Notify observer of progress.
			updateObserver(false);
		}

		private void updateObserver(boolean immediate) {
			FeedbackObserver currentObserver = observer;
			if (currentObserver != null)
				currentObserver.update(immediate);
		}

		interface FeedbackObserver {
			void update(boolean immediate);
		}
	}

	/**
	 * Transformation feedback that filters to only the preview class <i>(and its inner classes)</i>.
	 */
	private class PreviewFeedback implements TransformationFeedback {
		private final BiPredicate<ClassTransformer, ClassInfo> scope;
		private final BooleanSupplier cancelled;

		/**
		 * @param targetClass
		 * 		Class to preview.
		 */
		public PreviewFeedback(@Nonnull ClassInfo targetClass, @Nonnull TransformationPreset.ScopeMode mode,
		                       @Nonnull List<String> prefixes, @Nonnull BooleanSupplier cancelled) {
			this.scope = previewScope(targetClass, mode, prefixes);
			this.cancelled = cancelled;
		}

		@Override
		public boolean hasRequestedCancellation() {
			return cancelled.getAsBoolean();
		}

		@Override
		public boolean shouldTransform(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
		                               @Nonnull ClassBundle<?> bundle, @Nonnull ClassInfo classInfo,
		                               @Nonnull ClassTransformer transformer, int pass) {
			return scope.test(transformer, classInfo);
		}
	}

	/**
	 * Registered transformer metadata used by the selection tree and execution profile.
	 *
	 * @param type
	 * 		Transformer implementation type.
	 * @param instance
	 * 		Transformer instance used for metadata and ordering recommendations.
	 * @param identifier
	 * 		Dot-separated transformer identifier.
	 * @param name
	 * 		Translated transformer display name.
	 * @param parameters
	 * 		Transformer parameter definitions.
	 */
	private record TransformerDescriptor(@Nonnull Class<? extends JvmClassTransformer> type,
	                                     @Nonnull JvmClassTransformer instance,
	                                     @Nonnull String identifier,
	                                     @Nonnull String name,
	                                     @Nonnull List<TransformationParameter<?>> parameters) {}

	/**
	 * Tree node containing either a transformer category or a selectable transformer.
	 *
	 * @param name
	 * 		Display name for the node.
	 * @param descriptor
	 * 		Transformer descriptor for leaves, or {@code null} for categories.
	 */
	private record TransformerTreeNode(@Nonnull String name, @Nullable TransformerDescriptor descriptor) {}

	/**
	 * Selected transformer with its parameter values and active parameter editor popover.
	 */
	private static final class SelectedTransformer {
		private final TransformerDescriptor descriptor;
		private final Map<String, Object> parameterValues;
		private Popover popover;

		/**
		 * @param descriptor
		 * 		Transformer descriptor.
		 * @param parameterValues
		 * 		Parameter values, copied to isolate the selection.
		 */
		private SelectedTransformer(@Nonnull TransformerDescriptor descriptor, @Nonnull Map<String, Object> parameterValues) {
			this.descriptor = descriptor;
			this.parameterValues = new HashMap<>(parameterValues);
		}

		/**
		 * @return Transformer descriptor.
		 */
		@Nonnull
		TransformerDescriptor descriptor() {
			return descriptor;
		}

		/**
		 * @return Parameter values of the selection.
		 */
		@Nonnull
		Map<String, Object> parameterValues() {
			return parameterValues;
		}

		/**
		 * @return The active parameter editor popover, or {@code null} if none.
		 */
		@Nullable
		Popover popover() {
			return popover;
		}

		/**
		 * @param popover
		 * 		Parameter editor popover to track.
		 */
		void popover(@Nonnull Popover popover) {
			this.popover = popover;
		}
	}

	/**
	 * List cell for displaying the scope mode enum with a translated name.
	 */
	private static final class ScopeModeCell extends ListCell<TransformationPreset.ScopeMode> {
		@Override
		protected void updateItem(TransformationPreset.ScopeMode item, boolean isEmpty) {
			super.updateItem(item, isEmpty);

			if (item == null || isEmpty) {
				setText(null);
			} else {
				setText(switch (item) {
					case NONE -> Lang.get("deobf.scope.none");
					case BLACKLIST -> Lang.get("deobf.scope.blacklist");
					case WHITELIST -> Lang.get("deobf.scope.whitelist");
				});
			}
		}
	}
}
