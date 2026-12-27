package software.coley.recaf.ui.pane.editing.assembler;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.event.EventHandler;
import javafx.geometry.Bounds;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.CustomMenuItem;
import javafx.scene.control.IndexRange;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.stage.Popup;
import javafx.stage.PopupWindow;
import javafx.stage.Screen;
import javafx.util.Duration;
import org.fxmisc.richtext.CodeArea;
import org.fxmisc.richtext.model.TwoDimensional;
import org.kordamp.ikonli.carbonicons.CarbonIcons;
import org.reactfx.Subscription;
import software.coley.recaf.ui.control.FontIconView;
import software.coley.recaf.ui.control.richtext.Editor;
import software.coley.recaf.ui.control.richtext.EditorComponent;
import software.coley.recaf.util.ClipboardUtil;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Compact {@code Select only} floating toolbar for {@link AssemblerPane} instruction ranges.
 * Computes instruction count, net stack delta, locals/calls/branches, and offers 1-click transforms
 * ({@code No-op}, {@code Invert}, {@code Comment}, {@code Remove}, {@code Copy}) plus a vertical {@code ⋮} analysis popup.
 */
public final class AssemblerSelectionToolbar implements EditorComponent {
	private static final Map<String, String> BRANCH_INVERSIONS = Map.ofEntries(
			Map.entry("ifeq", "ifne"),
			Map.entry("ifne", "ifeq"),
			Map.entry("iflt", "ifge"),
			Map.entry("ifge", "iflt"),
			Map.entry("ifgt", "ifle"),
			Map.entry("ifle", "ifgt"),
			Map.entry("if_icmpeq", "if_icmpne"),
			Map.entry("if_icmpne", "if_icmpeq"),
			Map.entry("if_icmplt", "if_icmpge"),
			Map.entry("if_icmpge", "if_icmplt"),
			Map.entry("if_icmpgt", "if_icmple"),
			Map.entry("if_icmple", "if_icmpgt"),
			Map.entry("if_acmpeq", "if_acmpne"),
			Map.entry("if_acmpne", "if_acmpeq"),
			Map.entry("ifnull", "ifnonnull"),
			Map.entry("ifnonnull", "ifnull")
	);

	private final Popup popup = new Popup();
	private final Popup analysisPopup = new Popup();
	private final HBox bar = new HBox();
	private final PauseTransition debounce = new PauseTransition(Duration.millis(120));
	private final PauseTransition postReleaseDelay = new PauseTransition(Duration.millis(45));
	private final Consumer<AssemblerEditingActions.TextEdit> applyEdit;
	private Subscription subscription = Subscription.EMPTY;
	private Editor editor;
	private ContextMenu moreMenu;
	private boolean mouseSelecting;
	private double shownScrollX = Double.NaN;
	private double shownScrollY = Double.NaN;
	private final ChangeListener<IndexRange> selectionListener = (obs, oldSel, newSel) -> {
		if (newSel == null || newSel.getLength() == 0) {
			hide();
		} else if (!mouseSelecting) {
			debounce.playFromStart();
		}
	};
	private final ChangeListener<Boolean> focusListener = (obs, oldFocused, focused) -> {
		if (!Boolean.TRUE.equals(focused))
			mouseSelecting = false;
	};
	private final EventHandler<ScrollEvent> scrollFilter = e -> {
		if (popup.isShowing() && (Math.abs(e.getDeltaX()) > 0.5 || Math.abs(e.getDeltaY()) > 0.5))
			hide();
	};
	private final EventHandler<KeyEvent> keyFilter = e -> {
		if (e.getCode() == KeyCode.ESCAPE)
			hide();
	};
	private final EventHandler<MouseEvent> mousePressFilter = e -> {
		if (e.getButton() == MouseButton.PRIMARY) {
			mouseSelecting = true;
			debounce.stop();
			postReleaseDelay.stop();
			if (popup.isShowing())
				hide();
		}
	};
	private final EventHandler<MouseEvent> mouseReleaseFilter = e -> {
		if (e.getButton() == MouseButton.PRIMARY) {
			mouseSelecting = false;
			Platform.runLater(() -> {
				if (editor != null && !mouseSelecting && editor.getCodeArea().getSelection().getLength() > 0)
					postReleaseDelay.playFromStart();
			});
		}
	};

	public AssemblerSelectionToolbar(@Nonnull Consumer<AssemblerEditingActions.TextEdit> applyEdit) {
		this.applyEdit = applyEdit;
		bar.getStyleClass().add("selection-toolbar");
		popup.getContent().add(bar);
		popup.setAutoHide(true);
		popup.setAutoFix(false);
		popup.setAnchorLocation(PopupWindow.AnchorLocation.CONTENT_TOP_LEFT);
		popup.setConsumeAutoHidingEvents(false);
		popup.setHideOnEscape(true);
		analysisPopup.setAutoHide(true);
		analysisPopup.setAutoFix(false);
		analysisPopup.setAnchorLocation(PopupWindow.AnchorLocation.CONTENT_TOP_LEFT);
		analysisPopup.setHideOnEscape(true);
		debounce.setOnFinished(e -> showForSelection());
		postReleaseDelay.setOnFinished(e -> Platform.runLater(this::showForSelection));
	}

	@Override
	public void install(@Nonnull Editor editor) {
		this.editor = editor;
		CodeArea area = editor.getCodeArea();
		area.selectionProperty().addListener(selectionListener);
		area.focusedProperty().addListener(focusListener);
		subscription = Subscription.multi(
				area.viewportDirtyEvents().subscribe(e -> {
					if (popup.isShowing() && hasScrolled(area))
						hide();
				}),
				area.plainTextChanges().subscribe(e -> hide())
		);
		area.addEventFilter(ScrollEvent.SCROLL, scrollFilter);
		area.addEventFilter(KeyEvent.KEY_PRESSED, keyFilter);
		area.addEventFilter(MouseEvent.MOUSE_PRESSED, mousePressFilter);
		area.addEventFilter(MouseEvent.MOUSE_RELEASED, mouseReleaseFilter);
	}

	@Override
	public void uninstall(@Nonnull Editor editor) {
		hide();
		CodeArea area = editor.getCodeArea();
		area.selectionProperty().removeListener(selectionListener);
		area.focusedProperty().removeListener(focusListener);
		area.removeEventFilter(ScrollEvent.SCROLL, scrollFilter);
		area.removeEventFilter(KeyEvent.KEY_PRESSED, keyFilter);
		area.removeEventFilter(MouseEvent.MOUSE_PRESSED, mousePressFilter);
		area.removeEventFilter(MouseEvent.MOUSE_RELEASED, mouseReleaseFilter);
		subscription.unsubscribe();
		mouseSelecting = false;
		this.editor = null;
	}

	public void hide() {
		debounce.stop();
		postReleaseDelay.stop();
		shownScrollX = Double.NaN;
		shownScrollY = Double.NaN;
		if (moreMenu != null) {
			moreMenu.hide();
			moreMenu = null;
		}
		analysisPopup.hide();
		popup.hide();
	}

	private boolean hasScrolled(@Nonnull CodeArea area) {
		if (Double.isNaN(shownScrollX) || Double.isNaN(shownScrollY))
			return false;
		return Math.abs(area.getEstimatedScrollX() - shownScrollX) > 1.5
				|| Math.abs(area.getEstimatedScrollY() - shownScrollY) > 1.5;
	}

	private void showForSelection() {
		if (editor == null || mouseSelecting)
			return;
		CodeArea area = editor.getCodeArea();
		IndexRange sel = area.getSelection();
		if (sel.getLength() == 0 || area.getScene() == null || area.getScene().getWindow() == null
				|| !area.getScene().getWindow().isShowing()) {
			hide();
			return;
		}
		Bounds bounds = resolveSelectionBounds(area, sel);
		if (bounds == null)
			return;

		int startPara = area.offsetToPosition(sel.getStart(), TwoDimensional.Bias.Forward).getMajor();
		int endPara = area.offsetToPosition(sel.getEnd(), TwoDimensional.Bias.Backward).getMajor();
		RangeAnalysis analysis = analyzeLines(area, startPara, endPara);
		if (analysis.insnCount == 0) {
			hide();
			return;
		}

		bar.getChildren().clear();
		String deltaStr = analysis.stackDelta > 0 ? "+" + analysis.stackDelta : String.valueOf(analysis.stackDelta);
		Label summary = new Label(analysis.insnCount + (analysis.insnCount == 1 ? " insn" : " insns") + "  Δ " + deltaStr);
		summary.getStyleClass().add("sel-summary");
		bar.getChildren().add(summary);
		addSep();

		addBtn("No-op", CarbonIcons.CIRCLE_DASH, "sel-warn", () -> {
			applyEdit.accept(AssemblerEditingActions.replaceInstructionsWithNop(area.getText(), sel.getStart(), sel.getEnd()));
			hide();
		});
		if (!analysis.branches.isEmpty()) {
			addBtn("Invert", CarbonIcons.BRANCH, "sel-accent", () -> {
				invertBranches(area, startPara, endPara);
				hide();
			});
		}
		addBtn("Analyze", CarbonIcons.VIEW, null, () -> showAnalysisPopup(area, bounds, analysis));
		addSep();
		addMoreButton(area, sel, startPara, endPara, bounds, analysis);

		shownScrollX = area.getEstimatedScrollX();
		shownScrollY = area.getEstimatedScrollY();
		popup.show(area, bounds.getMinX(), bounds.getMinY());
		bar.applyCss();
		bar.layout();
		popup.sizeToScene();
		double w = bar.getLayoutBounds().getWidth() > 0 ? bar.getLayoutBounds().getWidth() : bar.prefWidth(-1);
		double h = bar.getLayoutBounds().getHeight() > 0 ? bar.getLayoutBounds().getHeight() : bar.prefHeight(-1);
		Rectangle2D screenBounds = activeVisualBounds(bounds);
		double x = bounds.getMinX() + Math.max(0, (bounds.getWidth() - w) / 2.0);
		x = Math.clamp(x, screenBounds.getMinX() + 8, Math.max(screenBounds.getMinX() + 8, screenBounds.getMaxX() - w - 8));
		double y = bounds.getMinY() - h - 6;
		if (y < screenBounds.getMinY() + 6)
			y = Math.min(bounds.getMaxY() + 6, screenBounds.getMaxY() - h - 6);
		popup.setAnchorX(x);
		popup.setAnchorY(y);
	}

	@Nullable
	private static Bounds resolveSelectionBounds(@Nonnull CodeArea area, @Nonnull IndexRange sel) {
		int len = area.getLength();
		int start = Math.clamp(sel.getStart(), 0, len);
		int end = Math.clamp(sel.getEnd(), start, len);
		if (end > start) {
			Bounds charBounds = area.getCharacterBoundsOnScreen(start, end).orElse(null);
			if (isValidBounds(charBounds))
				return charBounds;
		}
		Bounds selBounds = area.getSelectionBounds().orElse(null);
		if (isValidBounds(selBounds))
			return selBounds;
		if (start < len) {
			Bounds firstChar = area.getCharacterBoundsOnScreen(start, start + 1).orElse(null);
			if (isValidBounds(firstChar))
				return firstChar;
		}
		Bounds caretBounds = area.getCaretBounds().orElse(null);
		return isValidBounds(caretBounds) ? caretBounds : null;
	}

	private static boolean isValidBounds(@Nullable Bounds b) {
		return b != null && !b.isEmpty() && (b.getWidth() > 0 || b.getHeight() > 0)
				&& Double.isFinite(b.getMinX()) && Double.isFinite(b.getMinY());
	}

	@Nonnull
	private static Rectangle2D activeVisualBounds(@Nonnull Bounds anchor) {
		var screens = Screen.getScreensForRectangle(anchor.getMinX(), anchor.getMinY(),
				Math.max(1, anchor.getWidth()), Math.max(1, anchor.getHeight()));
		Screen screen = screens.isEmpty() ? Screen.getPrimary() : screens.getFirst();
		return screen.getVisualBounds();
	}

	private void addMoreButton(@Nonnull CodeArea area, @Nonnull IndexRange sel, int startPara, int endPara,
	                           @Nonnull Bounds bounds, @Nonnull RangeAnalysis analysis) {
		Button more = new Button();
		more.setFocusTraversable(false);
		more.getStyleClass().addAll("sel-btn", "sel-more");
		VBox dots = new VBox(2.2, new Circle(1.2), new Circle(1.2), new Circle(1.2));
		dots.setStyle("-fx-alignment: center;");
		for (Node n : dots.getChildren())
			((Circle) n).setFill(Color.web("#b0b5bf"));
		more.setGraphic(dots);
		more.setOnAction(e -> {
			if (moreMenu != null && moreMenu.isShowing()) {
				moreMenu.hide();
				return;
			}
			ContextMenu menu = new ContextMenu();
			menu.setAutoHide(true);
			menu.setHideOnEscape(true);

			Label ah = new Label("Analysis");
			ah.setStyle("-fx-font-size: 10px; -fx-font-weight: bold; -fx-text-fill: #7f8594; -fx-padding: 3 8 2 8;");
			menu.getItems().add(new CustomMenuItem(ah, false));
			menu.getItems().add(item("Analyze range details", CarbonIcons.VIEW, () -> showAnalysisPopup(area, bounds, analysis)));

			menu.getItems().add(new SeparatorMenuItem());
			Label eh = new Label("Transform");
			eh.setStyle("-fx-font-size: 10px; -fx-font-weight: bold; -fx-text-fill: #7f8594; -fx-padding: 3 8 2 8;");
			menu.getItems().add(new CustomMenuItem(eh, false));
			menu.getItems().add(item("No-op range (nop)", CarbonIcons.CIRCLE_DASH, () ->
					applyEdit.accept(AssemblerEditingActions.replaceInstructionsWithNop(area.getText(), sel.getStart(), sel.getEnd()))));
			if (!analysis.branches.isEmpty())
				menu.getItems().add(item("Invert branch opcode(s)", CarbonIcons.BRANCH, () -> invertBranches(area, startPara, endPara)));
			menu.getItems().add(item("Toggle line comment", CarbonIcons.ADD_COMMENT, () ->
					applyEdit.accept(AssemblerEditingActions.toggleLineComment(area.getText(), sel.getStart(), sel.getEnd()))));
			menu.getItems().add(item("Remove selected lines", CarbonIcons.TRASH_CAN, () -> removeLines(area, startPara, endPara)));
			menu.getItems().add(item("Copy instructions", CarbonIcons.COPY, () -> ClipboardUtil.copyString(area.getSelectedText())));

			moreMenu = menu;
			Bounds b = more.localToScreen(more.getBoundsInLocal());
			if (b != null)
				menu.show(more, b.getMinX(), b.getMaxY() + 4);
		});
		bar.getChildren().add(more);
	}

	private void showAnalysisPopup(@Nonnull CodeArea area, @Nonnull Bounds bounds, @Nonnull RangeAnalysis a) {
		VBox box = new VBox(5);
		box.getStyleClass().add("plug-popup");
		String deltaStr = a.stackDelta > 0 ? "+" + a.stackDelta : String.valueOf(a.stackDelta);
		Label title = new Label("Instruction range analysis (" + a.insnCount + " insns)");
		title.getStyleClass().add("plug-title");
		box.getChildren().addAll(
				title,
				kv("Net stack delta", deltaStr),
				kv("Calls", a.calls.isEmpty() ? "none" : String.join(", ", a.calls)),
				kv("Branches", a.branches.isEmpty() ? "none" : String.join(", ", a.branches)),
				kv("Locals touched", a.locals.isEmpty() ? "none" : String.join(", ", a.locals))
		);
		analysisPopup.getContent().setAll(box);
		analysisPopup.show(area, bounds.getMinX(), bounds.getMaxY() + 8);
	}

	private HBox kv(@Nonnull String key, @Nonnull String value) {
		Label k = new Label(key);
		k.getStyleClass().add("plug-key");
		Label v = new Label(value);
		v.getStyleClass().add("plug-val-text");
		v.setWrapText(true);
		v.setMaxWidth(280);
		return new HBox(10, k, v);
	}

	private void invertBranches(@Nonnull CodeArea area, int startPara, int endPara) {
		StringBuilder out = new StringBuilder();
		boolean changed = false;
		for (int i = startPara; i <= endPara; i++) {
			String line = area.getParagraph(i).getText();
			String trimmed = line.stripLeading();
			String indent = line.substring(0, line.length() - trimmed.length());
			String[] parts = trimmed.split("\\s+", 2);
			String inv = parts.length > 0 ? BRANCH_INVERSIONS.get(parts[0]) : null;
			if (inv != null) {
				out.append(indent).append(inv).append(parts.length > 1 ? " " + parts[1] : "");
				changed = true;
			} else {
				out.append(line);
			}
			if (i < endPara)
				out.append('\n');
		}
		if (!changed)
			return;
		int start = area.getAbsolutePosition(startPara, 0);
		int end = area.getAbsolutePosition(endPara, area.getParagraph(endPara).length());
		area.getUndoManager().preventMerge();
		area.replaceText(start, end, out.toString());
		area.getUndoManager().preventMerge();
	}

	private void removeLines(@Nonnull CodeArea area, int startPara, int endPara) {
		int start = area.getAbsolutePosition(startPara, 0);
		int end = endPara + 1 < area.getParagraphs().size()
				? area.getAbsolutePosition(endPara + 1, 0)
				: area.getAbsolutePosition(endPara, area.getParagraph(endPara).length());
		area.getUndoManager().preventMerge();
		area.replaceText(start, end, "");
		area.getUndoManager().preventMerge();
	}

	@Nonnull
	static RangeAnalysis analyzeLines(@Nonnull CodeArea area, int startPara, int endPara) {
		int count = 0;
		int delta = 0;
		List<String> calls = new ArrayList<>();
		List<String> branches = new ArrayList<>();
		Set<String> locals = new LinkedHashSet<>();

		for (int i = startPara; i <= endPara; i++) {
			String line = area.getParagraph(i).getText().trim();
			if (line.isEmpty() || line.startsWith("//") || line.startsWith(".") || line.endsWith(":"))
				continue;
			String[] parts = line.split("\\s+", 2);
			String op = parts[0];
			String rest = parts.length > 1 ? parts[1] : "";
			count++;
			delta += estimateStackDelta(op, rest);
			if (op.startsWith("invoke"))
				calls.add(rest);
			if (BRANCH_INVERSIONS.containsKey(op) || "goto".equals(op) || op.endsWith("switch"))
				branches.add(op + (rest.isEmpty() ? "" : " " + rest));
			if ((op.startsWith("iload") || op.startsWith("aload") || op.startsWith("lload")
					|| op.startsWith("fload") || op.startsWith("dload")
					|| op.startsWith("istore") || op.startsWith("astore") || op.startsWith("lstore")
					|| op.startsWith("fstore") || op.startsWith("dstore")) && !rest.isEmpty()) {
				locals.add(rest.split("\\s+")[0]);
			}
		}
		return new RangeAnalysis(count, delta, calls, branches, new ArrayList<>(locals));
	}

	private static int estimateStackDelta(@Nonnull String op, @Nonnull String operand) {
		return switch (op) {
			case "nop", "iinc", "goto", "i2b", "i2c", "i2s", "i2l", "l2i", "f2i", "i2f", "d2i", "checkcast" -> 0;
			case "aconst_null", "iconst_m1", "iconst_0", "iconst_1", "iconst_2", "iconst_3", "iconst_4", "iconst_5",
			     "bipush", "sipush", "ldc", "ldc_w", "new", "dup", "getstatic",
			     "iload", "aload", "fload", "iload_0", "iload_1", "iload_2", "iload_3",
			     "aload_0", "aload_1", "aload_2", "aload_3" -> 1;
			case "ldc2_w", "lload", "dload", "dup2" -> 2;
			case "pop", "istore", "astore", "fstore", "istore_0", "istore_1", "istore_2", "istore_3",
			     "astore_0", "astore_1", "astore_2", "astore_3", "putstatic",
			     "ifeq", "ifne", "iflt", "ifge", "ifgt", "ifle", "ifnull", "ifnonnull",
			     "ireturn", "areturn", "freturn", "athrow",
			     "iadd", "isub", "imul", "idiv", "irem", "iand", "ior", "ixor", "ishl", "ishr", "iushr",
			     "baload", "caload", "iaload", "aaload" -> -1;
			case "pop2", "putfield", "lstore", "dstore", "if_icmpeq", "if_icmpne", "if_icmplt",
			     "if_icmpge", "if_icmpgt", "if_icmple", "if_acmpeq", "if_acmpne" -> -2;
			case "bastore", "castore", "iastore", "aastore" -> -3;
			default -> 0;
		};
	}

	private void addBtn(@Nonnull String text, @Nullable CarbonIcons icon, @Nullable String cls, @Nonnull Runnable action) {
		Button btn = icon == null ? new Button(text) : new Button(text, new FontIconView(icon, 13));
		btn.setFocusTraversable(false);
		btn.getStyleClass().add("sel-btn");
		if (cls != null)
			btn.getStyleClass().add(cls);
		btn.setOnAction(e -> action.run());
		bar.getChildren().add(btn);
	}

	private void addSep() {
		Region sep = new Region();
		sep.getStyleClass().add("sel-sep");
		bar.getChildren().add(sep);
	}

	private MenuItem item(@Nonnull String text, @Nonnull CarbonIcons icon, @Nonnull Runnable action) {
		MenuItem mi = new MenuItem(text, new FontIconView(icon, 14));
		mi.setOnAction(e -> {
			hide();
			action.run();
		});
		return mi;
	}

	record RangeAnalysis(int insnCount, int stackDelta, @Nonnull List<String> calls,
	                     @Nonnull List<String> branches, @Nonnull List<String> locals) {}
}
