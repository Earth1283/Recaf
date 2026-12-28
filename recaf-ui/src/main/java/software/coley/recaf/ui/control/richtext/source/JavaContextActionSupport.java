package software.coley.recaf.ui.control.richtext.source;

import atlantafx.base.controls.Popover;
import atlantafx.base.theme.Styles;
import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
import javafx.collections.FXCollections;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuItem;
import javafx.scene.control.TextArea;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.VBox;
import org.fxmisc.richtext.CharacterHit;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.model.PlainTextChange;
import org.fxmisc.richtext.model.TwoDimensional;
import org.kordamp.ikonli.carbonicons.CarbonIcons;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import software.coley.collections.Unchecked;
import software.coley.recaf.RecafConstants;
import software.coley.recaf.analytics.logging.DebuggingLogger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.behavior.Closing;
import software.coley.recaf.info.AndroidClassInfo;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.InnerClassInfo;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.member.ClassMember;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.LocalVariablePathNode;
import software.coley.recaf.path.PathNode;
import software.coley.observables.ChangeListener;
import software.coley.recaf.services.cell.CellConfigurationService;
import software.coley.recaf.services.cell.context.ContextMenuProviderService;
import software.coley.recaf.services.cell.context.ContextSource;
import software.coley.recaf.services.comment.CommentManager;
import software.coley.recaf.services.comment.CommentUpdateListener;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.inheritance.InheritanceGraphService;
import software.coley.recaf.services.inheritance.InheritanceVertex;
import software.coley.recaf.services.navigation.Actions;
import software.coley.recaf.services.navigation.ClassNavigable;
import software.coley.recaf.services.navigation.Navigable;
import software.coley.recaf.services.navigation.UpdatableNavigable;
import software.coley.recaf.services.search.SearchService;
import software.coley.recaf.services.source.AstResolveResult;
import software.coley.recaf.services.source.AstService;
import software.coley.recaf.services.source.ResolverAdapter;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.ui.control.BoundLabel;
import software.coley.recaf.ui.control.FontIconView;
import software.coley.recaf.ui.control.richtext.Editor;
import software.coley.recaf.ui.control.richtext.VariableValueHover;
import software.coley.recaf.ui.control.richtext.EditorComponent;
import software.coley.recaf.ui.control.richtext.codelens.CodeLensGraphicFactory;
import software.coley.recaf.ui.control.richtext.codelens.CodeLensItem;
import software.coley.recaf.ui.control.richtext.codelens.CodeLensTracking;
import software.coley.recaf.ui.control.richtext.folding.FoldGutterGraphicFactory;
import software.coley.recaf.ui.control.richtext.folding.FoldRegion;
import software.coley.recaf.ui.control.richtext.folding.FoldTracking;
import software.coley.recaf.ui.control.richtext.inheritance.Inheritance;
import software.coley.recaf.ui.control.richtext.inheritance.InheritanceGutterGraphicFactory;
import software.coley.recaf.ui.control.richtext.inheritance.InheritanceTracking;
import software.coley.recaf.ui.control.richtext.inlay.InlayHint;
import software.coley.recaf.ui.control.richtext.inlay.InlayHintGraphicFactory;
import software.coley.recaf.ui.control.richtext.inlay.InlayHintTracking;
import software.coley.recaf.ui.control.richtext.suggest.java.JavaCompletionContext;
import software.coley.recaf.ui.pane.editing.ToolsContainerComponent;
import software.coley.recaf.ui.pane.editing.assembler.AssemblerContextActionSupport;
import software.coley.recaf.ui.pane.editing.jvm.DecompilerPaneConfig;
import software.coley.recaf.ui.pane.editing.tabs.FieldsAndMethodsPane;
import software.coley.recaf.util.EscapeUtil;
import software.coley.recaf.util.FxThreadUtil;
import software.coley.recaf.util.Handles;
import software.coley.recaf.util.Lang;
import software.coley.recaf.util.Menus;
import software.coley.recaf.util.threading.ThreadPoolFactory;
import software.coley.recaf.util.threading.ThreadUtil;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.sourcesolver.Parser;
import software.coley.sourcesolver.model.ClassModel;
import software.coley.sourcesolver.model.CompilationUnitModel;
import software.coley.sourcesolver.model.ErroneousModel;
import software.coley.sourcesolver.model.ImportModel;
import software.coley.sourcesolver.model.LambdaExpressionModel;
import software.coley.sourcesolver.model.LiteralExpressionModel;
import software.coley.sourcesolver.model.MethodBodyModel;
import software.coley.sourcesolver.model.MethodModel;
import software.coley.sourcesolver.model.Model;
import software.coley.sourcesolver.model.NamedModel;
import software.coley.sourcesolver.model.VariableModel;
import software.coley.sourcesolver.resolve.result.DescribableResolution;
import software.coley.sourcesolver.resolve.result.MethodResolution;
import software.coley.sourcesolver.resolve.result.Resolution;
import software.coley.sourcesolver.util.Range;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * Enables context actions on an {@link Editor} by parsing the source text as Java and modeling the AST.
 * The AST can then be used to get information required for operations offered by {@link ContextMenuProviderService}.
 *
 * @author Matt Coley
 * @see FieldsAndMethodsPane#setupSelectionNavigationListener(ClassNavigable) Originating call for {@link #select(ClassMember)}.
 * @see AssemblerContextActionSupport Alternative for context actions on assembly sources.
 * @see JavaContextActionManager Manager for adding select/resolve listeners.
 */
@Dependent
public class JavaContextActionSupport implements EditorComponent, UpdatableNavigable, Closing, JavaCompletionContext {
	private static final DebuggingLogger logger = Logging.get(JavaContextActionSupport.class);
	private static final long REPARSE_ELAPSED_TIME = 2_000L;
	private final ExecutorService parseThreadPool = ThreadPoolFactory.newSingleThreadExecutor("java-parse");
	private final NavigableMap<Integer, Integer> offsetMap = new TreeMap<>();
	private final AstAvailabilityButton astAvailabilityButton = new AstAvailabilityButton();
	private final InheritanceTracking inheritanceTracking = new InheritanceTracking();
	private final FoldTracking foldTracking = new FoldTracking();
	private final InlayHintTracking inlayHintTracking = new InlayHintTracking();
	private final CodeLensTracking codeLensTracking = new CodeLensTracking();
	private final VariableValueHover variableHover;
	private final SelectionActionToolbar selectionToolbar;
	private final FoldGutterGraphicFactory foldGutterGraphicFactory = new FoldGutterGraphicFactory();
	private final InlayHintGraphicFactory inlayHintGraphicFactory;
	private final CodeLensGraphicFactory codeLensGraphicFactory = new CodeLensGraphicFactory();
	private final InheritanceGutterGraphicFactory inheritanceGutterGraphicFactory;
	private final CellConfigurationService cellConfigurationService;
	private final JavaContextActionManager contextManager;
	private final AstService astService;
	private final CommentManager commentManager;
	private final SearchService searchService;
	private final Actions actions;
	private final DecompilerPaneConfig decompileConfig;
	private final InheritanceGraph graph;
	private final Workspace workspace;
	private final Parser parser;
	private final java.util.concurrent.atomic.AtomicLong codeLensGeneration = new java.util.concurrent.atomic.AtomicLong();
	private final ChangeListener<Boolean> inlayConfigListener = (ob, old, cur) -> populateInlayHints();
	private final ChangeListener<DecompilerPaneConfig.InlayHintMode> inlayModeListener = (ob, old, cur) -> populateInlayHints();
	private final ChangeListener<Integer> hoverDelayListener = (ob, old, cur) -> syncHoverDelay();
	private final ChangeListener<Boolean> codeLensConfigListener = (ob, old, cur) -> populateCodeLens();
	private final CommentUpdateListener commentUpdateListener = new CommentUpdateListener() {
		@Override
		public void onClassCommentUpdated(@Nonnull ClassPathNode updatedPath, @Nullable String comment) {
			if (path != null && path.getValue().getName().equals(updatedPath.getValue().getName()))
				populateCodeLens();
		}

		@Override
		public void onFieldCommentUpdated(@Nonnull ClassMemberPathNode updatedPath, @Nullable String comment) {
			ClassPathNode owner = updatedPath.getParent();
			if (path != null && owner != null && path.getValue().getName().equals(owner.getValue().getName()))
				populateCodeLens();
		}

		@Override
		public void onMethodCommentUpdated(@Nonnull ClassMemberPathNode updatedPath, @Nullable String comment) {
			ClassPathNode owner = updatedPath.getParent();
			if (path != null && owner != null && path.getValue().getName().equals(owner.getValue().getName()))
				populateCodeLens();
		}
	};
	private Future<?> lastFuture;
	private String lastParsedSource;
	private long lastTextChangeTimestamp;
	private volatile ClassPathNode path;
	private Runnable queuedSelectionTask;
	private volatile SelectionAfterParse selectionAfterParse;
	private List<String> lineNeedles = List.of();
	private String className;
	private volatile AstSnapshot ast;
	private Editor editor;
	private ContextMenu menu;

	@Inject
	public JavaContextActionSupport(@Nonnull CellConfigurationService cellConfigurationService,
	                                @Nonnull JavaContextActionManager contextManager,
	                                @Nonnull AstService astService,
	                                @Nonnull InheritanceGraphService graphService,
	                                @Nonnull CommentManager commentManager,
	                                @Nonnull SearchService searchService,
	                                @Nonnull Actions actions,
	                                @Nonnull DecompilerPaneConfig decompileConfig,
	                                @Nonnull WorkspaceManager workspaceManager) {
		this.inheritanceGutterGraphicFactory = new InheritanceGutterGraphicFactory(cellConfigurationService, actions);
		this.cellConfigurationService = cellConfigurationService;
		this.contextManager = contextManager;
		this.astService = astService;
		this.commentManager = commentManager;
		this.searchService = searchService;
		this.actions = actions;
		this.decompileConfig = decompileConfig;
		this.variableHover = new VariableValueHover(this::resolveVariableValue,
				() -> Duration.ofMillis(Math.max(150, decompileConfig.getHoverDelayMs().getValue())));
		this.selectionToolbar = new SelectionActionToolbar(this, actions);
		this.inlayHintGraphicFactory = new InlayHintGraphicFactory(
				() -> decompileConfig.getInlayHintMode().getValue() == DecompilerPaneConfig.InlayHintMode.HOVER);
		this.workspace = workspaceManager.getCurrent();
		this.graph = graphService.getOrCreateInheritanceGraph(workspace);
		parser = astService.getSharedJavaParser();
	}

	@PreDestroy
	private void cleanup() {
		codeLensGeneration.incrementAndGet();
		if (lastFuture != null)
			lastFuture.cancel(true);
		queuedSelectionTask = null;
		selectionAfterParse = null;
		parseThreadPool.close();
	}

	/**
	 * This button visually tells user the state of the AST parse, and is clickable for more information.
	 * It is intended to be added to {@link ToolsContainerComponent}.
	 *
	 * @return UI button/label detailing the current availability of the {@link #getUnit() AST unit}.
	 */
	@Nonnull
	public AstAvailabilityButton getAvailabilityButton() {
		return astAvailabilityButton;
	}

	@Nullable
	@Override
	public CompilationUnitModel getUnit() {
		AstSnapshot snapshot = ast;
		return snapshot == null ? null : snapshot.unit();
	}

	@Nonnull
	@Override
	public Workspace getWorkspace() {
		return workspace;
	}

	@Nullable
	@Override
	public ResolverAdapter getResolver() {
		AstSnapshot snapshot = ast;
		return snapshot == null ? null : snapshot.resolver();
	}

	/**
	 * Initializes the internal Java source parser.
	 *
	 * @param targetClass
	 * 		Class to initialize parser against.
	 */
	public void initialize(@Nonnull ClassInfo targetClass) {
		if (targetClass.isJvmClass()) {
			initialize(targetClass.asJvmClass());
		} else if (targetClass.isAndroidClass()) {
			initialize(targetClass.asAndroidClass());
		}
	}

	/**
	 * Initializes the internal Java source parser by converting the Android class to a Java class.
	 *
	 * @param targetClass
	 * 		Class to initialize parser against.
	 */
	private void initialize(@Nonnull AndroidClassInfo targetClass) {
		if (targetClass.canMapToJvmClass()) {
			initialize(targetClass.asJvmClass());
		}
	}

	/**
	 * Initializes the internal Java source parser.
	 *
	 * @param targetClass
	 * 		Class to initialize parser against.
	 */
	private void initialize(@Nonnull JvmClassInfo targetClass) {
		// Set name
		className = EscapeUtil.escapeStandard(targetClass.getName());
	}

	/**
	 * Schedules an AST parse job.
	 */
	public void scheduleAstParse() {
		if (editor == null)
			throw new IllegalStateException("Can only initialize after installed to an editor");

		// Do initial source parse
		if (!editor.getText().isBlank())
			handleLongDurationChange();
	}

	/**
	 * Schedules a parse and optionally restores the selected member in the replacement source.
	 *
	 * @param member Member to restore once the replacement source has been parsed.
	 */
	public void scheduleAstParse(@Nullable ClassMember member) {
		selectionAfterParse = member == null ? null : new SelectionAfterParse(editor.getText(), member);
		scheduleAstParse();
	}

	private record SelectionAfterParse(String source, ClassMember member) {}

	/**
	 * Narrows the next {@link #select(ClassMember) member selection} to one line of the member, which is the first
	 * line containing one of the needles. When none of them occurs the whole member stays selected.
	 * The needles apply once, to the next selection that runs, which may be delayed until the source has been parsed.
	 *
	 * @param needles
	 * 		Candidate texts in order of preference.
	 */
	public void setLineNeedles(@Nonnull List<String> needles) {
		lineNeedles = List.copyOf(needles);
	}

	/**
	 * Selects a member in the AST.
	 *
	 * @param member
	 * 		Member to select.
	 */
	public void select(@Nonnull ClassMember member) {
		AstSnapshot snapshot = ast;
		if (snapshot == null) {
			queuedSelectionTask = () -> select(member);
		} else {
			queuedSelectionTask = null;
			List<String> needles = lineNeedles;
			lineNeedles = List.of();
			CompilationUnitModel localUnit = snapshot.unit();
			ResolverAdapter localResolver = snapshot.resolver();
			try {
				for (ClassModel declaredClass : localUnit.getDeclaredClasses()) {
					if (member.isField()) {
						List<VariableModel> matchedFields = declaredClass.getFields().stream()
								.filter(v -> v.getName().equals(member.getName()))
								.toList();
						if (matchedFields.size() == 1) {
							// Only one field by the given name.
							selectMemberRange(matchedFields.getFirst().getRange(), needles);
						} else if (matchedFields.size() > 1) {
							// Multiple fields by the given name, need to differentiate by type.
							for (VariableModel field : matchedFields) {
								if (field.getType().resolve(localResolver) instanceof DescribableResolution fieldTypeResolution
										&& fieldTypeResolution.getDescribableEntry().getDescriptor().equals(member.getDescriptor())) {
									selectMemberRange(field.getRange(), needles);
									break;
								}
							}
						}
					} else {
						List<MethodModel> matchedMethods = declaredClass.getMethods().stream()
								.filter(m -> m.getName().equals(member.getName()))
								.toList();
						if (matchedMethods.size() == 1) {
							// Only one method by the given name.
							selectMemberRange(matchedMethods.getFirst().getRange(), needles);
						} else if (matchedMethods.size() > 1) {
							// Multiple methods by the given name, need to differentiate by signature.
							for (MethodModel method : matchedMethods) {
								if (method.resolve(localResolver) instanceof MethodResolution methodResolution
										&& methodResolution.getMethodEntry().getDescriptor().equals(member.getDescriptor())) {
									selectMemberRange(method.getRange(), needles);
									break;
								}
							}
						}
					}
				}
				Unchecked.checkedForEach(contextManager.getSelectListeners(),
						listener -> listener.onSelect(path.child(member)),
						(listener, t) -> logger.error("Exception thrown on select listener '{}'", listener.getClass(), t));
			} catch (Throwable t) {
				logger.error("Unhandled exception in Java context support - select '{}'", member.getName(), t);
			}
		}
	}

	/**
	 * Selects an inner class declaration in the AST.
	 *
	 * @param innerClass
	 * 		Inner class to select.
	 */
	public void select(@Nonnull InnerClassInfo innerClass) {
		AstSnapshot snapshot = ast;
		if (snapshot == null) {
			queuedSelectionTask = () -> select(innerClass);
		} else {
			queuedSelectionTask = null;
			CompilationUnitModel localUnit = snapshot.unit();
			ResolverAdapter localResolver = snapshot.resolver();
			try {
				ClassModel classModel = findInnerClassModel(localUnit, localResolver, innerClass);
				if (classModel != null)
					selectRange(classModel.getRange());
			} catch (Throwable t) {
				logger.error("Unhandled exception in Java context support - select inner '{}'", innerClass.getInnerClassName(), t);
			}
		}
	}

	/**
	 * Selects the range of a member in the {@link #editor}, or only the line in it that has one of the needles.
	 * Must be called on the FX thread.
	 *
	 * @param range
	 * 		Range of the member.
	 * @param needles
	 * 		Candidate texts of the line to narrow the selection to, in order of preference. Can be empty.
	 */
	private void selectMemberRange(@Nonnull Range range, @Nonnull List<String> needles) {
		LineSearch.Span line = needles.isEmpty() ? null : LineSearch.find(editor.getText(), range.begin(), range.end(), needles);
		if (line == null) {
			selectRange(range);
			return;
		}
		CodeArea area = editor.getCodeArea();
		area.selectRange(line.end(), line.start());
		editor.showParagraphAtCenter(area.getCurrentParagraph());
	}

	/**
	 * Selects the range in the {@link #editor}.
	 * Must be called on the FX thread.
	 *
	 * @param range
	 * 		Range to select.
	 */
	private void selectRange(@Nonnull Range range) {
		CodeArea area = editor.getCodeArea();
		area.selectRange(range.end(), range.begin());
		editor.showParagraphAtCenter(area.getCurrentParagraph());
	}

	/**
	 * @param pos
	 * 		Offset in the source.
	 *
	 * @return Resolution of content at the given offset.
	 */
	@Nullable
	public AstResolveResult resolvePosition(int pos) {
		return resolvePosition(pos, true);
	}

	/**
	 * @param pos
	 * 		Offset in the source.
	 * @param resolveLambdas
	 *        {@code true} to resolve lambdas, {@code false} to skip them.
	 *
	 * @return Path of the enclosing class/member declaration at the offset.
	 */
	@Nullable
	public PathNode<?> getEnclosingDeclarationPath(int pos, boolean resolveLambdas) {
		AstSnapshot snapshot = ast;
		ClassPathNode localPath = path;

		// Skip if we don't have a valid AST to work with.
		if (snapshot == null || localPath == null)
			return null;
		ResolverAdapter localResolver = snapshot.resolver();

		// Resolve the class we're in at the current position.
		int astPos = offset(pos);
		ClassModel classModel = findInnermostClass(snapshot.classes(), astPos);

		// No class? No enclosing declaration path to return.
		if (classModel == null)
			return null;

		// Check if we're in a lambda expression, and if so return the synthetic method that represents it.
		if (resolveLambdas) {
			ClassMemberPathNode lambdaPath = getEnclosingLambdaPath(localResolver, classModel, astPos, localPath);
			if (lambdaPath != null)
				return lambdaPath;
		}

		// Check if we're in a member declaration, and if so return that path.
		ClassMemberPathNode memberPath = getEnclosingMemberPath(localResolver, classModel, astPos);
		if (memberPath != null)
			return memberPath;
		return getClassPath(localResolver, classModel, localPath);
	}

	@Override
	public int mapCurrentPositionToAst(int pos) {
		return offset(pos);
	}

	@Nullable
	@Override
	public Resolution resolveRawPositionSilently(int pos) {
		return resolveRawPositionSilently(pos, true);
	}

	@Nullable
	private AstResolveResult resolvePosition(int pos, boolean doOffset) {
		AstSnapshot snapshot = ast;
		if (snapshot == null) return null;
		if (doOffset) pos = offset(pos);
		AstResolveResult result = snapshot.resolver().resolveThenAdapt(pos);
		if (result != null) {
			int finalPos = pos;
			Unchecked.checkedForEach(contextManager.getResolveListeners(),
					listener -> listener.onResolve(result, finalPos),
					(listener, t) -> logger.error("Exception thrown on resolve listener '{}'", listener.getClass(), t));
		}
		return result;
	}

	@Nullable
	private Resolution resolveRawPositionSilently(int pos, boolean doOffset) {
		AstSnapshot snapshot = ast;
		if (snapshot == null)
			return null;
		if (doOffset)
			pos = offset(pos);
		return snapshot.resolver().resolveAt(pos, null);
	}

	/**
	 * Handle updating the offset-map so that we do not need to do a full reparse of the source.
	 * <br>
	 * When the user makes small changes, its unlikely they will be immediately doing context actions in that area.
	 * We can take advantage of this by not recomputing the AST model for every change, but instead tracking where
	 * text inserts/deletions occur. We can them map a position in the current text to the original parsed AST.
	 *
	 * @param change
	 * 		Text changed.
	 */
	private void handleShortDurationChange(@Nonnull PlainTextChange change) {
		try {
			int position = change.getPosition();
			int offset = change.getNetLength();
			offsetMap.merge(position, offset, Integer::sum);

			// Record timestamp of last change.
			long time = System.currentTimeMillis();
			long lastTime = lastTextChangeTimestamp;
			lastTextChangeTimestamp = time;

			// Ideally this would be using a push-back mechanism instead of a basic time diff check...
			// This method isn't perfect, but is sufficient to avoid excessive redraws.
			//
			// We should register this method as a text-change observer last so any system
			// that will rely on accurate tracking state will have already updated before we redraw.
			// As stated before this is not perfect and a final refresh should occur to ensure no de-syncs,
			// but is sufficient for now.
			if (time - lastTime > 100)
				FxThreadUtil.run(() -> editor.redrawParagraphGraphics());
		} catch (Throwable t) {
			logger.error("Unhandled exception merging offset-maps with new text-change", t);
		}
	}

	/**
	 * Handle a full reparse of the source, updating the {@link #ast}.
	 */
	private void handleLongDurationChange() {
		// Skip if parser is not ready yet.
		if (parser == null)
			return;

		// Skip if we already shut down the pool.
		if (parseThreadPool.isShutdown())
			return;

		// Cancel last parse future if not complete
		if (lastFuture != null && !lastFuture.isDone())
			lastFuture.cancel(true);

		// Do parsing on BG thread, it can be slower on complex inputs.
		lastFuture = parseThreadPool.submit(ThreadUtil.wrap(() -> {
			String text = editor.getText();

			// Skip if the source hasn't changed since the last time.
			// This may occur when the user inserts some text, then removes it, resulting in the original text again.
			if (text.equals(lastParsedSource)) {
				logger.debugging(l -> l.info("Skipping AST parse, source has not changed"));
				return;
			}
			lastParsedSource = text;

			// When code changes are made we want to notify users that while an existing unit is available
			// an up-to-date one is still pending.
			if (ast != null)
				astAvailabilityButton.setNewParseInProgress();

			// Parse the current source
			long start = System.currentTimeMillis();
			String classNameEsc = EscapeUtil.escapeStandardAndUnicodeWhitespace(className);
			logger.debugging(l -> l.info("Starting AST parse..."));
			try {
				CompilationUnitModel resultingUnit;
				synchronized (parser) {
					// Underlying javac internals are not thread safe so we synchronize on the parser here.
					resultingUnit = parser.parse(text);
				}
				long diffMs = (System.currentTimeMillis() - start);
				if (resultingUnit.getDeclaredClasses().isEmpty()) {
					ast = null;

					logger.warn("Could not create Java AST model from source of: {} after {}ms", classNameEsc, diffMs);
					astAvailabilityButton.setUnavailable();
					inheritanceTracking.clear();
					foldTracking.clear();
					inlayHintTracking.clear();
					codeLensTracking.clear();

					//redraw to remove any stale gutters
					FxThreadUtil.run(() -> {
						codeLensTracking.syncParagraphStyles();
						editor.redrawParagraphGraphics();
					});
				} else {
					ResolverAdapter newResolver = astService.newJavaResolver(workspace, getPath(), resultingUnit);
					List<ClassModel> classes = resultingUnit.getRecursiveChildrenOfType(ClassModel.class);
					AstSnapshot newSnapshot = new AstSnapshot(resultingUnit, newResolver, classes);
					ast = newSnapshot;

					logger.debugging(l -> l.info("AST parsed successfully, took {}ms", diffMs));
					astAvailabilityButton.setAvailable();
					populateInheritanceTracking();
					populateFoldTracking();
					populateInlayHints();
					populateCodeLens();
					applySemanticHighlighting(newSnapshot, text);
					FxThreadUtil.run(() -> {
						if (editor != null && ast == newSnapshot && text.equals(editor.getText()))
							selectionToolbar.refreshAfterParse();
					});

					// Run queued selection task
					if (queuedSelectionTask != null)
						FxThreadUtil.run(queuedSelectionTask);

					SelectionAfterParse selection = selectionAfterParse;
					if (selection != null && selection.source().equals(text)) {
						FxThreadUtil.run(() -> {
							if (selectionAfterParse == selection && ast == newSnapshot && text.equals(editor.getText())) {
								selectionAfterParse = null;
								select(selection.member());
							}
						});
					}
				}
			} catch (Throwable ex) {
				long diffMs = (System.currentTimeMillis() - start);
				logger.warn("Parse error from source of: {} after {}ms", classNameEsc, diffMs, ex);
				astAvailabilityButton.setParserError(ex);
			}

			// Wipe offset map now that we have a new AST
			offsetMap.clear();
		}));
	}

	/**
	 * Parse the AST for method declarations and find inheritance relationships with parents/children.
	 */
	private void populateInheritanceTracking() {
		Workspace localWorkspace = workspace;
		AstSnapshot snapshot = ast;
		if (localWorkspace == null || snapshot == null)
			return;
		ResolverAdapter localResolver = snapshot.resolver();
		CompletableFuture.supplyAsync(() -> {
			List<Inheritance> inheritances = new ArrayList<>();
			for (ClassModel classModel : snapshot.classes()) {
				// Resolve what class each model represents.
				PathNode<?> classPath = getResolvedPath(localResolver, classModel);
				if (classPath == null)
					continue;
				ClassPathNode resolvedClassPath = classPath.getPathOfType(ClassInfo.class);
				if (resolvedClassPath == null)
					continue;

				// Get vertex in inheritance graph for the resolved class.
				ClassInfo resolvedClass = resolvedClassPath.getValue();
				InheritanceVertex resolvedVertex = graph.getVertex(resolvedClass.getName());
				if (resolvedVertex == null)
					continue;

				// Gather parents and children from inheritance graph.
				// - Note: The map values may be null if the class is not in the workspace.
				Map<InheritanceVertex, ClassPathNode> children = resolvedVertex.allChildren()
						.collect(IdentityHashMap::new, (m, v) -> m.put(v, localWorkspace.findClass(v.getName())), IdentityHashMap::putAll);
				Map<InheritanceVertex, ClassPathNode> parents = resolvedVertex.allParents()
						.collect(IdentityHashMap::new, (m, v) -> m.put(v, localWorkspace.findClass(v.getName())), IdentityHashMap::putAll);

				// For all methods in this model, find matching methods in parents/children and track them.
				for (MethodModel methodModel : classModel.getMethods()) {
					int methodResolvePos = methodModel.getModifiers().getRange().end();
					int methodLinePos = methodModel.getReturnType().getRange().end();
					if (methodLinePos <= 0)
						methodLinePos = methodResolvePos;
					if (methodLinePos <= 0 && methodModel.getMethodBody() != null)
						methodLinePos = methodModel.getMethodBody().getRange().begin();
					int line = 1 + editor.getCodeArea().offsetToPosition(methodLinePos, TwoDimensional.Bias.Forward).getMajor();

					// Resolve what method each model represents.
					ClassMemberPathNode resolvedMethodPath = getMemberPath(localResolver, methodModel);
					if (resolvedMethodPath == null)
						continue;
					ClassMember resolvedMethod = resolvedMethodPath.getValue();

					// Collect methods in parents/children.
					String methodName = resolvedMethod.getName();
					String methodDesc = resolvedMethod.getDescriptor();
					children.forEach((child, childClassPath) -> {
						if (child.hasMethod(methodName, methodDesc)) {
							ClassMemberPathNode childMethodPath = childClassPath.child(methodName, methodDesc);
							if (childMethodPath != null)
								inheritances.add(new Inheritance.Child(line, childMethodPath));
						}
					});
					parents.forEach((parent, parentClassPath) -> {
						if (parent.hasMethod(methodName, methodDesc) && !isBlacklistedParent(parent, methodName, methodDesc)) {
							ClassMemberPathNode parentMethodPath = parentClassPath.child(methodName, methodDesc);
							if (parentMethodPath != null)
								inheritances.add(new Inheritance.Parent(line, parentMethodPath));
						}
					});
				}
			}
			return inheritances;
		}, ThreadUtil.executor()).thenAcceptAsync(items -> {
			inheritanceTracking.clear();
			inheritanceTracking.addItems(items);
			editor.redrawParagraphGraphics();
		}, FxThreadUtil.executor());
	}

	/**
	 * Certain methods on Object are so commonly overridden that they add more noise than value to the inheritance gutter.
	 *
	 * @param parent
	 * 		Parent vertex to check.
	 * @param methodName
	 * 		Method name to check.
	 * @param methodDesc
	 * 		Method descriptor to check.
	 *
	 * @return {@code true} if the parent method is blacklisted, {@code false} otherwise.
	 */
	private boolean isBlacklistedParent(@Nonnull InheritanceVertex parent, @Nonnull String methodName, @Nonnull String methodDesc) {
		return "java/lang/Object".equals(parent.getName())
				&& ("toString".equals(methodName)
				|| "hashCode".equals(methodName)
				|| "equals".equals(methodName)
				|| "<init>".equals(methodName));
	}

	/**
	 * Parse the AST for foldable regions and update the {@link #foldTracking}.
	 */
	private void populateFoldTracking() {
		AstSnapshot snapshot = ast;
		if (snapshot == null || editor == null)
			return;
		CompilationUnitModel localUnit = snapshot.unit();

		CompletableFuture.supplyAsync(() -> {
			List<FoldRegion> regions = new ArrayList<>();

			List<ImportModel> imports = localUnit.getImports();
			if (imports.size() > 1)
				addFoldRegion(regions, imports.getFirst().getRange().begin(), imports.getLast().getRange().end());

			for (ClassModel classModel : snapshot.classes()) {
				Range classRange = classModel.getRange();
				NamedModel classNameModel = classModel.getNameModel();
				int classStart = classNameModel == null ? classRange.begin() : classNameModel.getRange().begin();
				addFoldRegion(regions, classStart, classRange.end());

				for (MethodModel methodModel : classModel.getMethods()) {
					MethodBodyModel body = methodModel.getMethodBody();
					if (body != null)
						addFoldRegion(regions, body.getRange().begin(), body.getRange().end());
				}
			}
			return regions;
		}, ThreadUtil.executor()).thenAcceptAsync(regions -> {
			foldTracking.setRegions(regions);
			editor.redrawParagraphGraphics();
		}, FxThreadUtil.executor());
	}

	/**
	 * Parse the AST for inlay hints and update {@link #inlayHintTracking}.
	 */
	private void syncHoverDelay() {
		Editor localEditor = editor;
		if (localEditor != null)
			FxThreadUtil.run(() -> variableHover.syncDelay(localEditor));
	}

	private void populateInlayHints() {
		if (!decompileConfig.getShowInlayHints().getValue()
				|| decompileConfig.getInlayHintMode().getValue() == DecompilerPaneConfig.InlayHintMode.OFF) {
			inlayHintTracking.clear();
			if (editor != null)
				FxThreadUtil.run(() -> editor.redrawParagraphGraphics());
			return;
		}
		AstSnapshot snapshot = ast;
		if (snapshot == null || editor == null)
			return;
		CompletableFuture.supplyAsync(() -> JavaInlayHints.collect(snapshot.unit(), snapshot.resolver()), ThreadUtil.executor())
				.thenAcceptAsync(hints -> {
					if (ast != snapshot || editor == null)
						return;
					inlayHintTracking.clear();
					inlayHintTracking.addItems(hints);
					editor.redrawParagraphGraphics();
				}, FxThreadUtil.executor())
				.exceptionally(t -> {
					logger.error("Failed to compute inlay hints", t);
					return null;
				});
	}

	private void applySemanticHighlighting(@Nonnull AstSnapshot snapshot,
	                                       @Nonnull String expectedSource) {
		CompletableFuture.supplyAsync(() -> JavaSemanticHighlighter.collect(snapshot.unit(), snapshot.resolver()), ThreadUtil.executor())
				.thenAcceptAsync(spans -> {
					if (spans.isEmpty() || editor == null || ast != snapshot || !expectedSource.equals(editor.getText()))
						return;
					var current = editor.getCodeArea().getStyleSpans(0, editor.getTextLength());
					if (current.length() != expectedSource.length())
						return;
					editor.setStyleSpans(0, JavaSemanticHighlighter.merge(current, spans));
				}, FxThreadUtil.executor())
				.exceptionally(t -> {
					logger.debug("Semantic highlighting skipped", t);
					return null;
				});
	}

	/**
	 * @return Floating selection toolbar attached to this editor.
	 */
	@Nonnull
	public SelectionActionToolbar getSelectionToolbar() {
		return selectionToolbar;
	}

	@Nullable
	JavaConstantExpressions.Replacement constantReplacementForSelection(String source, int start, int end) {
		AstSnapshot snapshot = ast;
		if (snapshot == null || !source.equals(snapshot.unit().getInputSource()))
			return null;
		return JavaConstantExpressions.replacementForSelection(snapshot.unit(), snapshot.resolver(), start, end);
	}

	/**
	 * Collect CodeLens reference counts and saved comments for declarations and update {@link #codeLensTracking}.
	 */
	private void populateCodeLens() {
		boolean showRefs = decompileConfig.getShowCodeLensReferences().getValue();
		boolean showComments = decompileConfig.getShowCodeLensComments().getValue();
		if (!showRefs && !showComments) {
			codeLensGeneration.incrementAndGet();
			codeLensTracking.clear();
			if (editor != null) {
				FxThreadUtil.run(() -> {
					codeLensTracking.syncParagraphStyles();
					editor.redrawParagraphGraphics();
				});
			}
			return;
		}
		AstSnapshot snapshot = ast;
		if (snapshot == null || editor == null)
			return;

		long gen = codeLensGeneration.incrementAndGet();
		CompletableFuture.supplyAsync(() -> JavaCodeLens.collect(
				snapshot.unit(),
				snapshot.resolver(),
				workspace,
				commentManager,
				searchService,
				actions,
				showRefs,
				showComments,
				() -> codeLensGeneration.get() != gen || editor == null
		), ThreadUtil.executor()).thenAcceptAsync(items -> {
			if (codeLensGeneration.get() != gen || ast != snapshot || editor == null)
				return;
			codeLensTracking.clear();
			codeLensTracking.addItems(items);
			codeLensTracking.syncParagraphStyles();
			editor.redrawParagraphGraphics();
		}, FxThreadUtil.executor()).exceptionally(t -> {
			logger.error("Failed to compute CodeLens headers", t);
			return null;
		});
	}

	/**
	 * Adds a fold region for the given offset range.
	 *
	 * @param regions
	 * 		Collection to add to.
	 * @param beginOffset
	 * 		Range start offset in the text.
	 * @param endOffset
	 * 		Range end offset in the text.
	 */
	private void addFoldRegion(@Nonnull List<FoldRegion> regions, int beginOffset, int endOffset) {
		if (beginOffset < 0 || endOffset <= beginOffset)
			return;

		CodeArea area = editor.getCodeArea();
		int startLine = 1 + area.offsetToPosition(beginOffset, TwoDimensional.Bias.Forward).getMajor();
		int endLine = 1 + area.offsetToPosition(endOffset, TwoDimensional.Bias.Backward).getMajor();
		if (endLine > startLine)
			regions.add(new FoldRegion(startLine, endLine));
	}

	/**
	 * Offsets the given input index.
	 *
	 * @param index
	 * 		Input index.
	 *
	 * @return Offset index based on values in {@link #offsetMap} up until the given index.
	 *
	 * @see #handleShortDurationChange(PlainTextChange)
	 */
	private int offset(int index) {
		if (offsetMap.isEmpty())
			return index;
		NavigableMap<Integer, Integer> subOffsetMap = offsetMap.subMap(0, true, index, false);
		int offset = -subOffsetMap.values().stream().mapToInt(i -> i).sum();
		logger.debugging(l -> l.info("Offset request hit index: {} --> {}", index, index + offset));
		return index + offset;
	}

	@Nullable
	private MenuItem createLocalUsagesAction(@Nonnull CodeArea area, int position, double screenX, double screenY) {
		AstSnapshot snapshot = ast;
		if (snapshot == null)
			return null;
		CompilationUnitModel localUnit = snapshot.unit();
		String source = localUnit.getInputSource();
		if (!source.equals(area.getText()))
			return null;
		VariableModel declaration = JavaVariableUsages.resolveAt(localUnit, position);
		if (declaration == null)
			return null;
		return Menus.action("menu.search.find-usages", CarbonIcons.CODE_REFERENCE, () -> {
			if (source.equals(area.getText()))
				showLocalUsages(area, source, JavaVariableUsages.find(declaration), screenX, screenY);
		});
	}

	@Nullable
	private VariableValueHover.Preview resolveVariableValue(int offset) {
		AstSnapshot snapshot = ast;
		if (snapshot == null || parseThreadPool.isShutdown() || !snapshot.unit().getInputSource().equals(editor.getText()))
			return null;
		return JavaVariableValues.resolve(snapshot.unit(), snapshot.resolver(), offset);
	}

	private void showLocalUsages(@Nonnull CodeArea area, @Nonnull String source, @Nonnull List<Range> usages,
	                            double screenX, double screenY) {
		ListView<Range> locations = new ListView<>(FXCollections.observableList(usages));
		locations.setPlaceholder(new BoundLabel(Lang.getBinding("menu.search.find-usages.empty")));
		locations.setPrefSize(560, Math.clamp(usages.size() * 28 + 8, 64, 330));
		locations.setCellFactory(ignored -> new ListCell<>() {
			@Override
			protected void updateItem(Range range, boolean empty) {
				super.updateItem(range, empty);
				if (empty || range == null || range.begin() >= area.getLength()) {
					setText(null);
					return;
				}
				var location = area.offsetToPosition(range.begin(), TwoDimensional.Bias.Forward);
				String line = area.getParagraph(location.getMajor()).getText().strip();
				setText(Lang.get("menu.search.find-usages.location").formatted(location.getMajor() + 1, location.getMinor() + 1, line));
			}
		});
		Popover popup = new Popover(locations);
		popup.setAutoHide(true);
		Runnable navigate = () -> {
			Range range = locations.getSelectionModel().getSelectedItem();
			if (range != null && editor != null && source.equals(area.getText())) {
				popup.hide();
				selectRange(range);
				area.requestFocus();
			}
		};
		locations.setOnKeyPressed(event -> {
			if (event.getCode() == KeyCode.ENTER) {
				navigate.run();
				event.consume();
			}
		});
		locations.setOnMouseClicked(event -> {
			if (event.getButton() == MouseButton.PRIMARY && event.getClickCount() == 2)
				navigate.run();
		});
		popup.show(area, screenX, screenY);
		locations.getSelectionModel().selectFirst();
		locations.requestFocus();
	}

	@Override
	public void install(@Nonnull Editor editor) {
		this.editor = editor;
		variableHover.install(editor);
		selectionToolbar.install(editor);

		// Setup inheritance, fold, inlay hint, and CodeLens tracking first.
		inheritanceTracking.install(editor);
		foldTracking.install(editor);
		inlayHintTracking.install(editor);
		codeLensTracking.install(editor);

		// Now we register our own text change listeners.
		editor.getTextChangeEventStream()
				.addObserver(this::handleShortDurationChange);
		editor.getTextChangeEventStream().successionEnds(Duration.ofMillis(REPARSE_ELAPSED_TIME))
				.addObserver(e -> handleLongDurationChange());

		// Setup inheritance gutter graphics/tracking.
		editor.setComponent(InheritanceTracking.COMPONENT_KEY, inheritanceTracking);
		editor.getRootLineGraphicFactory().addLineGraphicFactory(inheritanceGutterGraphicFactory);

		// Setup code folding gutter graphics/tracking.
		editor.setComponent(FoldTracking.COMPONENT_KEY, foldTracking);
		editor.getRootLineGraphicFactory().addLineGraphicFactory(foldGutterGraphicFactory);

		// Setup inlay hints and CodeLens headers.
		editor.setComponent(InlayHintTracking.COMPONENT_KEY, inlayHintTracking);
		editor.getRootLineGraphicFactory().addLineGraphicFactory(inlayHintGraphicFactory);
		editor.setComponent(CodeLensTracking.COMPONENT_KEY, codeLensTracking);
		editor.getRootLineGraphicFactory().addLineGraphicFactory(codeLensGraphicFactory);
		commentManager.addCommentListener(commentUpdateListener);
		decompileConfig.getShowInlayHints().addChangeListener(inlayConfigListener);
		decompileConfig.getInlayHintMode().addChangeListener(inlayModeListener);
		decompileConfig.getHoverDelayMs().addChangeListener(hoverDelayListener);
		decompileConfig.getShowCodeLensReferences().addChangeListener(codeLensConfigListener);
		decompileConfig.getShowCodeLensComments().addChangeListener(codeLensConfigListener);

		// Setup context-menu on right-click.
		CodeArea area = editor.getCodeArea();
		area.setOnContextMenuRequested(e -> {
			// Close old menu
			if (menu != null) {
				menu.hide();
				menu = null;
			}

			// Check AST model has been generated
			AstSnapshot snapshot = ast;
			if (snapshot == null) {
				logger.warn("Could not request context menu, AST model not available");
				return;
			}

			// Convert the event position to line/column
			CharacterHit hit = area.hit(e.getX(), e.getY());
			TwoDimensional.Position hitPos = area.offsetToPosition(hit.getInsertionIndex(),
					TwoDimensional.Bias.Backward);
			int line = hitPos.getMajor() + 1; // Position is 0 indexed
			int column = hitPos.getMinor();

			// Sync caret
			area.moveTo(hit.getInsertionIndex());

			// Create menu
			int offsetHitIndex = offset(hit.getInsertionIndex());
			Object literalValue = findSearchableLiteralValue(snapshot.unit(), offsetHitIndex);
			if (literalValue != null) {
				menu = cellConfigurationService.contextMenuOfConstant(literalValue);
			} else {
				AstResolveResult result = resolvePosition(offsetHitIndex, false);
				MenuItem localUsages = createLocalUsagesAction(area, hit.getInsertionIndex(), e.getScreenX(), e.getScreenY());
				if (result != null) {
					PathNode<?> path = result.path();
					logger.debugging(l -> l.info("Path at offset '{}' = {}", offsetHitIndex, path));

					// Map the result's declaration state to a context-source.
					ContextSource source = result.isDeclaration() ? ContextSource.DECLARATION : ContextSource.REFERENCE;
					if (localUsages == null || path instanceof LocalVariablePathNode)
						menu = cellConfigurationService.contextMenuOf(source, path);
				}
				if (localUsages != null) {
					if (menu == null)
						menu = new ContextMenu();
					menu.getItems().add(localUsages);
				}
			}

			// Show menu
			if (menu != null) {
				menu.setAutoHide(true);
				menu.setHideOnEscape(true);
				menu.show(area.getScene().getWindow(), e.getScreenX(), e.getScreenY());
				menu.requestFocus();
			} else {
				logger.warn("No recognized class or member at selected position [line {}, column {}]", line, column);
			}
		});
	}

	@Override
	public void uninstall(@Nonnull Editor editor) {
		commentManager.removeCommentListener(commentUpdateListener);
		decompileConfig.getShowInlayHints().removeChangeListener(inlayConfigListener);
		decompileConfig.getInlayHintMode().removeChangeListener(inlayModeListener);
		decompileConfig.getHoverDelayMs().removeChangeListener(hoverDelayListener);
		decompileConfig.getShowCodeLensReferences().removeChangeListener(codeLensConfigListener);
		decompileConfig.getShowCodeLensComments().removeChangeListener(codeLensConfigListener);
		codeLensGeneration.incrementAndGet();
		selectionToolbar.uninstall(editor);
		variableHover.uninstall(editor);
		inheritanceTracking.uninstall(editor);
		foldTracking.uninstall(editor);
		inlayHintTracking.uninstall(editor);
		codeLensTracking.uninstall(editor);
		editor.getRootLineGraphicFactory().removeLineGraphicFactory(inheritanceGutterGraphicFactory);
		editor.getRootLineGraphicFactory().removeLineGraphicFactory(foldGutterGraphicFactory);
		editor.getRootLineGraphicFactory().removeLineGraphicFactory(inlayHintGraphicFactory);
		editor.getRootLineGraphicFactory().removeLineGraphicFactory(codeLensGraphicFactory);
		editor.getCodeArea().setOnContextMenuRequested(null);
		editor.setComponent(InheritanceTracking.COMPONENT_KEY, null);
		editor.setComponent(FoldTracking.COMPONENT_KEY, null);
		editor.setComponent(InlayHintTracking.COMPONENT_KEY, null);
		editor.setComponent(CodeLensTracking.COMPONENT_KEY, null);
		this.editor = null;
	}

	@Nonnull
	@Override
	public ClassPathNode getPath() {
		return path;
	}

	@Nonnull
	@Override
	public Collection<Navigable> getNavigableChildren() {
		return Collections.emptyList();
	}

	@Override
	public void requestFocus() {
		// no-op
	}

	@Override
	public void disable() {
		close();
	}

	@Override
	public void close() {
		FxThreadUtil.run(() -> {
			variableHover.hide();
			selectionToolbar.hide();
		});
		if (!parseThreadPool.isShutdown())
			parseThreadPool.shutdownNow();
	}

	@Override
	public void onUpdatePath(@Nonnull PathNode<?> path) {
		if (path instanceof ClassPathNode classPath) {
			this.path = classPath;

			// Re-initialize the parser if the path updates.
			// This addresses situations where changes to the class introduce new type dependencies.
			// If we used the existing parser, the newly added types would be unresolvable.
			ClassInfo classInfo = classPath.getValue();
			ThreadUtil.run(() -> initialize(classInfo));
		}
	}

	@Nullable
	protected static Object findSearchableLiteralValue(@Nonnull CompilationUnitModel unit, int position) {
		Model model = unit;
		Model child;
		while ((child = model.getChildAtPosition(position)) != null && !(child instanceof ErroneousModel))
			model = child;

		if (!(model instanceof LiteralExpressionModel literal))
			return null;

		Object content = literal.getContent();
		return switch (literal.getKind()) {
			case STRING -> content instanceof String ? content : null;
			case INT, LONG, FLOAT, DOUBLE -> content instanceof Number ? content : null;
			default -> null;
		};
	}

	@Nullable
	protected static ClassModel findInnermostClass(@Nonnull List<ClassModel> classes, int astPos) {
		ClassModel innermost = null;
		for (ClassModel candidate : classes) {
			Range candidateRange = candidate.getRange();
			if (!candidateRange.isWithin(astPos))
				continue;
			if (innermost == null || candidateRange.length() < innermost.getRange().length())
				innermost = candidate;
		}
		return innermost;
	}

	@Nullable
	protected static ClassModel findInnerClassModel(@Nonnull CompilationUnitModel unit,
	                                                @Nonnull ResolverAdapter resolver,
	                                                @Nonnull InnerClassInfo innerClass) {
		for (ClassModel classModel : unit.getRecursiveChildrenOfType(ClassModel.class)) {
			PathNode<?> resolvedPath = getResolvedPath(resolver, classModel);
			ClassPathNode classPath = resolvedPath == null ? null : resolvedPath.getPathOfType(ClassInfo.class);
			if (classPath != null && innerClass.getInnerClassName().equals(classPath.getValue().getName()))
				return classModel;
		}
		return null;
	}

	@Nullable
	protected static ClassMemberPathNode getEnclosingLambdaPath(@Nonnull ResolverAdapter resolver,
	                                                            @Nonnull ClassModel classModel,
	                                                            int astPos,
	                                                            @Nonnull ClassPathNode fallbackPath) {
		// Pick the innermost lambda at the given position. There can be nested lambdas too.
		LambdaExpressionModel lambda = classModel.getRecursiveChildrenOfType(LambdaExpressionModel.class).stream()
				.filter(candidate -> candidate.getRange().isWithin(astPos))
				.filter(candidate -> candidate.getParentOfType(ClassModel.class) == classModel)
				.min(Comparator.comparingInt(candidate -> candidate.getRange().length()))
				.orElse(null);
		if (lambda == null)
			return null;

		MethodModel enclosingMethod = lambda.getParentOfType(MethodModel.class);
		if (enclosingMethod == null)
			return null;

		List<LambdaExpressionModel> classLambdas = classModel.getRecursiveChildrenOfType(LambdaExpressionModel.class).stream()
				.filter(candidate -> candidate.getParentOfType(ClassModel.class) == classModel)
				.sorted(Comparator.comparingInt(candidate -> candidate.getRange().begin()))
				.toList();
		ClassPathNode classPath = getClassPath(resolver, classModel, fallbackPath);
		ClassMemberPathNode bytecodePath = getEnclosingLambdaPathFromBytecode(resolver, classPath, enclosingMethod, lambda, classLambdas);
		if (bytecodePath != null)
			return bytecodePath;

		int lambdaIndex = -1;
		for (int i = 0; i < classLambdas.size(); i++) {
			if (classLambdas.get(i) == lambda) {
				lambdaIndex = i;
				break;
			}
		}
		if (lambdaIndex < 0)
			return null;

		String enclosingMethodName;
		if (enclosingMethod.isStaticInitializer())
			enclosingMethodName = "static";
		else if (enclosingMethod.getName().equals(classModel.getName()))
			enclosingMethodName = "new";
		else
			enclosingMethodName = enclosingMethod.getName();

		String namedLambdaName = "lambda$" + enclosingMethodName + "$" + lambdaIndex;
		String unnamedLambdaName = "lambda$" + lambdaIndex;
		for (MethodMember method : classPath.getValue().getMethods()) {
			if (!method.hasSyntheticModifier())
				continue;
			String methodName = method.getName();
			if (!methodName.equals(namedLambdaName) && !methodName.equals(unnamedLambdaName))
				continue;
			return classPath.child(methodName, method.getDescriptor());
		}

		return null;
	}

	@Nullable
	private static ClassMemberPathNode getEnclosingLambdaPathFromBytecode(@Nonnull ResolverAdapter resolver,
	                                                                      @Nonnull ClassPathNode classPath,
	                                                                      @Nonnull MethodModel enclosingMethod,
	                                                                      @Nonnull LambdaExpressionModel lambda,
	                                                                      @Nonnull List<LambdaExpressionModel> classLambdas) {
		if (!classPath.getValue().isJvmClass())
			return null;

		ClassMemberPathNode sourceMethodPath = getMemberPath(resolver, enclosingMethod);
		if (sourceMethodPath == null)
			return null;

		List<LambdaExpressionModel> methodLambdas = classLambdas.stream()
				.filter(candidate -> candidate.getParentOfType(MethodModel.class) == enclosingMethod)
				.filter(candidate -> candidate.getParentOfType(LambdaExpressionModel.class) == null)
				.toList();
		int methodLambdaIndex = -1;
		for (int i = 0; i < methodLambdas.size(); i++) {
			if (methodLambdas.get(i) == lambda) {
				methodLambdaIndex = i;
				break;
			}
		}
		if (methodLambdaIndex < 0)
			return null;

		JvmClassInfo classInfo = classPath.getValue().asJvmClass();
		String className = classInfo.getName();
		List<MethodMember> lambdaTargets = new ArrayList<>();
		try {
			MethodMember sourceMethod = sourceMethodPath.getValueAsMethod();
			ClassReader reader = classInfo.getClassReader();
			reader.accept(new ClassVisitor(RecafConstants.getAsmVersion()) {
				@Override
				public MethodVisitor visitMethod(int access, String name, String descriptor,
				                                 String signature, String[] exceptions) {
					if (!sourceMethod.getName().equals(name) || !sourceMethod.getDescriptor().equals(descriptor))
						return null;

					return new MethodVisitor(RecafConstants.getAsmVersion()) {
						@Override
						public void visitInvokeDynamicInsn(String invokedName, String invokedDescriptor,
						                                   Handle bootstrapMethodHandle, Object... bootstrapMethodArguments) {
							if (!Handles.META_FACTORY.equals(bootstrapMethodHandle) || bootstrapMethodArguments.length < 2
									|| !(bootstrapMethodArguments[1] instanceof Handle implementation)
									|| !className.equals(implementation.getOwner()))
								return;
							MethodMember target = classInfo.getDeclaredMethod(implementation.getName(), implementation.getDesc());
							if (target != null)
								lambdaTargets.add(target);
						}
					};
				}
			}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		} catch (Throwable t) {
			logger.debugging(l -> l.warn("Failed to read bytecode for class '{}' to resolve lambda target", className, t));
			return null;
		}

		if (lambdaTargets.size() > methodLambdas.size())
			lambdaTargets.removeIf(target -> !target.hasSyntheticModifier());
		if (lambdaTargets.size() != methodLambdas.size())
			return null;

		return classPath.child(lambdaTargets.get(methodLambdaIndex));
	}

	@Nullable
	private static ClassMemberPathNode getEnclosingMemberPath(@Nonnull ResolverAdapter resolver,
	                                                          @Nonnull ClassModel classModel,
	                                                          int astPos) {
		// Check for method declarations first.
		for (MethodModel methodModel : classModel.getMethods()) {
			if (!methodModel.getRange().isWithin(astPos))
				continue;
			ClassMemberPathNode path = getMemberPath(resolver, methodModel);
			if (path != null)
				return path;
		}

		// Check for field declarations last.
		for (VariableModel fieldModel : classModel.getFields()) {
			if (!fieldModel.getRange().isWithin(astPos))
				continue;
			ClassMemberPathNode path = getMemberPath(resolver, fieldModel);
			if (path != null)
				return path;
		}

		return null;
	}

	@Nullable
	private static ClassMemberPathNode getMemberPath(@Nonnull ResolverAdapter resolver, int astPos) {
		PathNode<?> path = getResolvedPath(resolver, astPos);
		if (path == null)
			return null;
		return path.getPathOfType(ClassMember.class);
	}

	@Nullable
	private static ClassMemberPathNode getMemberPath(@Nonnull ResolverAdapter resolver, @Nonnull MethodModel method) {
		PathNode<?> path = getResolvedPath(resolver, method);
		if (path == null)
			return null;
		return path.getPathOfType(ClassMember.class);
	}

	@Nullable
	private static ClassMemberPathNode getMemberPath(@Nonnull ResolverAdapter resolver, @Nonnull VariableModel field) {
		PathNode<?> path = getResolvedPath(resolver, field);
		if (path == null)
			return null;
		return path.getPathOfType(ClassMember.class);
	}

	@Nonnull
	private static ClassPathNode getClassPath(@Nonnull ResolverAdapter resolver,
	                                          @Nonnull ClassModel classModel,
	                                          @Nonnull ClassPathNode fallbackPath) {
		PathNode<?> path = getResolvedPath(resolver, classModel);
		if (path == null)
			return fallbackPath;

		ClassPathNode classPath = path.getPathOfType(ClassInfo.class);
		if (classPath == null)
			return fallbackPath;

		return classPath;
	}

	@Nullable
	private static PathNode<?> getResolvedPath(@Nonnull ResolverAdapter resolver, @Nonnull Model model) {
		AstResolveResult result = resolver.adapt(model.resolve(resolver), model);
		if (result == null)
			return null;
		return result.path();
	}

	@Nullable
	private static PathNode<?> getResolvedPath(@Nonnull ResolverAdapter resolver, int astPos) {
		AstResolveResult result = resolver.resolveThenAdapt(astPos);
		if (result == null)
			return null;
		return result.path();
	}

	/**
	 * Snapshot of the current AST state.
	 *
	 * @param unit
	 * 		Parsed compilation unit.
	 * @param resolver
	 * 		Resolver bound to the unit.
	 * @param classes
	 * 		All class models in the unit, including nested and anonymous ones.
	 */
	private record AstSnapshot(@Nonnull CompilationUnitModel unit,
	                           @Nonnull ResolverAdapter resolver,
	                           @Nonnull List<ClassModel> classes) {}

	/**
	 * Button/label detailing the current availability of the {@link #ast AST}.
	 */
	public static class AstAvailabilityButton extends Button {
		private AstAvailabilityButton() {
			textProperty().bind(Lang.getBinding("java.parse-state.initial"));
			setGraphic(new FontIconView(CarbonIcons.DOCUMENT_UNKNOWN));
			getStyleClass().addAll(Styles.ACCENT, Styles.FLAT);
			setOnAction(e -> {
				Popover popover = new Popover();
				popover.setContentNode(new BoundLabel(Lang.getBinding("java.parse-state.initial-details")));
				popover.setArrowLocation(Popover.ArrowLocation.BOTTOM_RIGHT);
				popover.show(this);
			});
		}

		/**
		 * Called when AST unit is good to use.
		 */
		private void setAvailable() {
			FxThreadUtil.run(() -> setVisible(false));
		}

		/**
		 * Called when an AST unit exists, but a new one is being made.
		 */
		private void setNewParseInProgress() {
			FxThreadUtil.run(() -> {
				setOnAction(e -> {
					Popover popover = new Popover();
					popover.setContentNode(new BoundLabel(Lang.getBinding("java.parse-state.new-progress-details")));
					popover.setArrowLocation(Popover.ArrowLocation.BOTTOM_RIGHT);
					popover.show(this);
				});
				textProperty().unbind();
				textProperty().bind(Lang.getBinding("java.parse-state.new-progress"));
				setVisible(true);
			});
		}

		/**
		 * Called when a new AST unit was requested, but nothing was returned by the parser.
		 */
		private void setUnavailable() {
			FxThreadUtil.run(() -> {
				setOnAction(null);
				textProperty().unbind();
				textProperty().bind(Lang.getBinding("java.parse-state.error"));
				setVisible(true);
			});
		}

		/**
		 * Called when a new AST unit was requested, but an error occurred in parsing.
		 *
		 * @param error
		 * 		The exception result from the parser.
		 */
		private void setParserError(@Nonnull Throwable error) {
			FxThreadUtil.run(() -> {
				textProperty().unbind();
				textProperty().bind(Lang.getBinding("java.parse-state.error"));
				setOnAction(e -> {
					BoundLabel title = new BoundLabel(Lang.getBinding("java.parse-state.error-details"));

					String exceptionType = error.getClass().getSimpleName();
					String message = error.getMessage();

					TextArea errorTextArea = new TextArea();
					errorTextArea.setEditable(false);
					errorTextArea.setText(exceptionType + "\n" + "=".repeat(exceptionType.length()) + "\n" + message);

					Popover popover = new Popover();
					popover.setContentNode(new VBox(title, errorTextArea));
					popover.setArrowLocation(Popover.ArrowLocation.BOTTOM_RIGHT);
					popover.show(this);
				});
				setVisible(true);
			});
		}
	}
}
