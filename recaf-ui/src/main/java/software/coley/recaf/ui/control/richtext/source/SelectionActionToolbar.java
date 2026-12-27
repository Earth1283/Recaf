package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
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
import javafx.scene.shape.Circle;
import javafx.stage.Popup;
import javafx.stage.PopupWindow;
import javafx.stage.Screen;
import javafx.util.Duration;
import org.fxmisc.richtext.CodeArea;
import org.kordamp.ikonli.carbonicons.CarbonIcons;
import org.objectweb.asm.Type;
import org.reactfx.Subscription;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.IncompletePathException;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.services.navigation.Actions;
import software.coley.recaf.services.source.AstResolveResult;
import software.coley.recaf.ui.control.FontIconView;
import software.coley.recaf.ui.control.richtext.Editor;
import software.coley.recaf.ui.control.richtext.EditorComponent;
import software.coley.recaf.ui.pane.search.StringSearchPane;
import software.coley.recaf.services.search.match.StringPredicateProvider;
import software.coley.recaf.util.ClipboardUtil;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compact IntelliJ-style floating selection toolbar shown strictly when text is selected.
 * Offers forgiving AST resolution, 1-click source patches (true/false, invert, no-op, stub with
 * commented unreachable body, fold/decode), and a grouped vertical overflow ({@code ⋮}) menu.
 */
public final class SelectionActionToolbar implements EditorComponent {
	private static final Pattern RETURN_LINE = Pattern.compile("^(\\s*)return\\s+(.+?);?\\s*$");
	private static final Pattern IF_LINE = Pattern.compile("^(\\s*)if\\s*\\((.+)\\)\\s*\\{?\\s*$");
	private static final Pattern BOOL_EXPR = Pattern.compile("(==|!=|&&|\\|\\||<=|>=|\\.(?:startsWith|endsWith|equals|equalsIgnoreCase|contains|isEmpty|matches)\\s*\\(|^!\\s*[A-Za-z_(])");
	private static final Pattern B64_STRING = Pattern.compile("^\"([A-Za-z0-9+/=]{12,})\"$");
	private static final Pattern METHOD_DECL = Pattern.compile("\\b([A-Za-z_][\\w$]*)\\s*\\([^)]*\\)\\s*\\{");

	private final JavaContextActionSupport support;
	private final Actions actions;
	private final Popup popup = new Popup();
	private final PlugConstantsPopup plugPopup = new PlugConstantsPopup();
	private final HBox bar = new HBox();
	private final PauseTransition debounce = new PauseTransition(Duration.millis(120));
	private final PauseTransition postReleaseDelay = new PauseTransition(Duration.millis(45));
	private Subscription subscription = Subscription.EMPTY;
	private Editor editor;
	private ContextMenu moreMenu;
	private Consumer<String> onPatchListener;
	private boolean mouseSelecting;
	private double shownScrollX = Double.NaN;
	private double shownScrollY = Double.NaN;
	private final javafx.beans.value.ChangeListener<IndexRange> selectionListener = (obs, oldSel, newSel) -> {
		if (newSel == null || newSel.getLength() == 0) {
			hide();
		} else if (!mouseSelecting) {
			// Keyboard selection (Shift+Arrow, Cmd/Ctrl+A) or programmatic selection.
			debounce.playFromStart();
		}
	};
	private final javafx.beans.value.ChangeListener<Boolean> focusListener = (obs, oldFocused, focused) -> {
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
			// Run after RichTextFX & SelectedWordHighlighting finish handling MOUSE_RELEASED.
			Platform.runLater(() -> {
				if (editor != null && !mouseSelecting && editor.getCodeArea().getSelection().getLength() > 0)
					postReleaseDelay.playFromStart();
			});
		}
	};

	public SelectionActionToolbar(@Nonnull JavaContextActionSupport support, @Nonnull Actions actions) {
		this.support = support;
		this.actions = actions;
		bar.getStyleClass().add("selection-toolbar");
		popup.getContent().add(bar);
		popup.setAutoHide(true);
		popup.setAutoFix(false);
		popup.setAnchorLocation(PopupWindow.AnchorLocation.CONTENT_TOP_LEFT);
		popup.setConsumeAutoHidingEvents(false);
		popup.setHideOnEscape(true);
		debounce.setOnFinished(e -> showForCurrentSelection());
		postReleaseDelay.setOnFinished(e -> Platform.runLater(this::showForCurrentSelection));
	}

	/**
	 * @param listener
	 * 		Optional callback notified with a short patch summary whenever a quick patch modifies the editor buffer.
	 */
	public void setOnPatchListener(@Nullable Consumer<String> listener) {
		this.onPatchListener = listener;
	}

	@Override
	public void install(@Nonnull Editor editor) {
		this.editor = editor;
		CodeArea area = editor.getCodeArea();
		area.selectionProperty().addListener(selectionListener);
		area.focusedProperty().addListener(focusListener);
		subscription = Subscription.multi(
				area.viewportDirtyEvents().subscribe(e -> {
					// RichTextFX fires viewportDirty during selection/style-span layout even when scroll did not move;
					// only dismiss when the popup is already showing and the viewport actually scrolled.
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
		plugPopup.hide();
		if (moreMenu != null) {
			moreMenu.hide();
			moreMenu = null;
		}
		popup.hide();
	}

	void refreshAfterParse() {
		if (popup.isShowing() && (moreMenu == null || !moreMenu.isShowing()))
			showForCurrentSelection();
	}

	private boolean hasScrolled(@Nonnull CodeArea area) {
		if (Double.isNaN(shownScrollX) || Double.isNaN(shownScrollY))
			return false;
		return Math.abs(area.getEstimatedScrollX() - shownScrollX) > 1.5
				|| Math.abs(area.getEstimatedScrollY() - shownScrollY) > 1.5;
	}

	private void showForCurrentSelection() {
		if (editor == null || mouseSelecting)
			return;
		CodeArea area = editor.getCodeArea();
		IndexRange sel = area.getSelection();
		if (sel.getLength() == 0 || area.getScene() == null || area.getScene().getWindow() == null
				|| !area.getScene().getWindow().isShowing()) {
			hide();
			return;
		}
		String raw = area.getSelectedText();
		if (raw == null || raw.isBlank()) {
			hide();
			return;
		}
		Bounds bounds = resolveSelectionBounds(area, sel);
		if (bounds == null)
			return;

		bar.getChildren().clear();
		if (!populateActions(area, sel, raw)) {
			hide();
			return;
		}

		// Show snugly above the selection (using layout bounds, excluding drop-shadow padding),
		// clamped to the active display's visual bounds.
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

	/**
	 * Resolves on-screen bounds for {@code sel} without relying solely on {@link CodeArea#getSelectionBounds()},
	 * which can return empty/0-sized bounds immediately after style-span updates or across layout passes.
	 */
	@Nullable
	static Bounds resolveSelectionBounds(@Nonnull CodeArea area, @Nonnull IndexRange sel) {
		int len = area.getLength();
		int start = Math.clamp(sel.getStart(), 0, len);
		int end = Math.clamp(sel.getEnd(), start, len);
		if (end > start) {
			// Character range bounds compute directly from TextFlow geometry (same API used by VariableValueHover).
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
	static Rectangle2D activeVisualBounds(@Nonnull Bounds anchor) {
		var screens = Screen.getScreensForRectangle(anchor.getMinX(), anchor.getMinY(),
				Math.max(1, anchor.getWidth()), Math.max(1, anchor.getHeight()));
		Screen screen = screens.isEmpty() ? Screen.getPrimary() : screens.getFirst();
		return screen.getVisualBounds();
	}

	private boolean populateActions(@Nonnull CodeArea area, @Nonnull IndexRange sel, @Nonnull String raw) {
		String clean = stripEdgePunct(raw);
		int startPara = area.offsetToPosition(sel.getStart(), org.fxmisc.richtext.model.TwoDimensional.Bias.Forward).getMajor();
		int endPara = area.offsetToPosition(sel.getEnd(), org.fxmisc.richtext.model.TwoDimensional.Bias.Backward).getMajor();
		boolean singleLine = startPara == endPara;
		String fullLine = singleLine ? area.getParagraph(startPara).getText() : "";
		boolean editable = area.isEditable();
		if (addConstantAction(area, sel, raw, startPara, endPara))
			return true;

		// 1. Try forgiving AST identifier resolution on single-line selections.
		AstResolveResult resolved = singleLine ? resolveForgiving(area, sel, clean) : null;
		if (resolved != null && resolved.path() != null && !clean.contains(" ")) {
			PathNode<?> path = resolved.path();
			String name = path instanceof ClassMemberPathNode cmp ? cmp.getValue().getName()
					: path instanceof ClassPathNode cp ? cp.getValue().getName() : clean;
			addBtn("Goto", CarbonIcons.ARROW_RIGHT, "sel-accent", () -> {
				try {
					actions.gotoDeclaration(path);
				} catch (IncompletePathException ignored) {}
				hide();
			});
			addBtn("Refs", CarbonIcons.CODE_REFERENCE, null, () -> {
				if (path instanceof ClassPathNode cp) {
					actions.findClassUsages(cp.getValue().getName());
				} else if (path instanceof ClassMemberPathNode cmp) {
					ClassPathNode owner = cmp.getParent();
					if (owner != null)
						actions.findMemberUsages(owner.getValue().getName(), cmp.getValue().getName(), cmp.getValue().getDescriptor());
				}
				hide();
			});
			addBtn("Rename", CarbonIcons.TAG_EDIT, null, () -> {
				actions.rename(path);
				hide();
			});
			if (editable && path instanceof ClassMemberPathNode cmp && cmp.getValue() instanceof MethodMember method) {
				Type ret = Type.getMethodType(method.getDescriptor()).getReturnType();
				if (ret.getSort() == Type.BOOLEAN) {
					addSep();
					addBtn("true", null, "sel-good", () -> stubMethodInEditor(area, method.getName(), "return true;", "stub " + method.getName() + "() → true"));
					addBtn("false", null, "sel-danger", () -> stubMethodInEditor(area, method.getName(), "return false;", "stub " + method.getName() + "() → false"));
				} else if (ret.getSort() == Type.VOID) {
					addSep();
					addBtn("No-op", CarbonIcons.CIRCLE_DASH, "sel-warn", () -> stubMethodInEditor(area, method.getName(), "return;", "no-op " + method.getName() + "()"));
				}
			}
			addSep();
			addMoreButton(area, sel, path, name, startPara, endPara);
			return true;
		}

		// 2. Single-line `return ...;` statement.
		if (singleLine && editable) {
			Matcher ret = RETURN_LINE.matcher(fullLine);
			if (ret.matches() && (clean.startsWith("return") || fullLine.contains(clean))) {
				String indent = ret.group(1);
				String expr = ret.group(2);
				if (expr.equals("true") || expr.equals("false") || BOOL_EXPR.matcher(expr).find() || isBooleanMethodAt(area, startPara)) {
					addChip("return");
					addBtn("true", null, "sel-good", () -> replaceLine(area, startPara, indent + "return true;", "return true;"));
					addBtn("false", null, "sel-danger", () -> replaceLine(area, startPara, indent + "return false;", "return false;"));
					addSep();
					addMoreButton(area, sel, null, clean, startPara, endPara);
					return true;
				}
			}
		}

		// 3. Single-line `if (...)` condition.
		if (singleLine && editable) {
			Matcher ifm = IF_LINE.matcher(fullLine);
			if (ifm.matches() && (clean.startsWith("if") || ifm.group(2).contains(clean))) {
				String cond = ifm.group(2);
				addChip("if");
				addBtn("true", null, "sel-good", () -> replaceInLine(area, startPara, cond, "true", "if (true)"));
				addBtn("false", null, "sel-danger", () -> replaceInLine(area, startPara, cond, "false", "if (false)"));
				addBtn("Invert", CarbonIcons.BRANCH, "sel-warn", () -> replaceInLine(area, startPara, cond, invertBoolean(cond), "invert condition"));
				addSep();
				addMoreButton(area, sel, null, cond, startPara, endPara);
				return true;
			}
		}

		// 4. Forgiving boolean expression anywhere.
		if (singleLine && editable && BOOL_EXPR.matcher(clean).find() && clean.length() <= 140) {
			addChip("boolean");
			addBtn("true", null, "sel-good", () -> replaceSelection(area, sel, "true", clean + " → true"));
			addBtn("false", null, "sel-danger", () -> replaceSelection(area, sel, "false", clean + " → false"));
			addBtn("Invert", CarbonIcons.BRANCH, "sel-warn", () -> replaceSelection(area, sel, invertBoolean(clean), "invert boolean"));
			addSep();
			addMoreButton(area, sel, null, clean, startPara, endPara);
			return true;
		}

		// 5. String literal (with automatic Base64 decode offer!).
		if (singleLine && clean.startsWith("\"") && clean.endsWith("\"") && clean.length() >= 2) {
			String decoded = tryDecodeBase64(clean);
			addChip(decoded != null ? "base64" : "String");
			if (decoded != null && editable)
				addBtn("Decode", CarbonIcons.MAGIC_WAND, "sel-warn", () -> replaceSelection(area, sel, "\"" + decoded + "\"", "decode Base64"));
			if (editable)
				addBtn("Empty", CarbonIcons.CIRCLE_DASH, null, () -> replaceSelection(area, sel, "\"\"", "empty string"));
			addBtn("Search", CarbonIcons.SEARCH, null, () -> {
				StringSearchPane pane = actions.openNewStringSearch();
				pane.stringPredicateIdProperty().setValue(StringPredicateProvider.KEY_EQUALS);
				pane.setSearchValue(decoded != null ? decoded : clean.substring(1, clean.length() - 1));
				hide();
			});
			addSep();
			addMoreButton(area, sel, null, clean, startPara, endPara);
			return true;
		}

		// 6. Numeric / bitwise literal or constant expression.
		if (singleLine && editable && clean.matches("[0-9xXa-fA-F\\s+\\-*/%^&|()<>]+") && clean.chars().anyMatch(Character::isDigit)) {
			addChip("int");
			addBtn("= 0", null, null, () -> replaceSelection(area, sel, "0", clean + " → 0"));
			addBtn("= 1", null, null, () -> replaceSelection(area, sel, "1", clean + " → 1"));
			addSep();
			addMoreButton(area, sel, null, clean, startPara, endPara);
			return true;
		}

		// 7. Generic single/multi-line block — still real actionable patches!
		int count = endPara - startPara + 1;
		addChip(count == 1 ? "1 line" : count + " lines");
		if (editable) {
			addBtn("No-op", CarbonIcons.CIRCLE_DASH, "sel-warn", () -> commentLines(area, startPara, endPara));
			addBtn("Remove", CarbonIcons.TRASH_CAN, "sel-danger", () -> removeLines(area, startPara, endPara));
		}
		addBtn("Copy", CarbonIcons.COPY, null, () -> {
			ClipboardUtil.copyString(raw);
			hide();
		});
		addSep();
		addMoreButton(area, sel, null, clean, startPara, endPara);
		return true;
	}

	private boolean addConstantAction(CodeArea area, IndexRange selection, String raw, int startPara, int endPara) {
		if (raw.length() > 4096)
			return false;
		String withoutLeadingWhitespace = raw.stripLeading();
		String expression = withoutLeadingWhitespace.stripTrailing();
		int start = selection.getStart() + raw.length() - withoutLeadingWhitespace.length();
		var edit = support.constantReplacementForSelection(area.getText(), start, start + expression.length());
		if (edit == null)
			return false;
		String literal = edit.literal();

		if (area.isEditable()) {
			// Preserve token boundaries when replacing a parenthesized expression after a minus.
			String replacement = literal.startsWith("-") && edit.start() > 0 && area.getText(edit.start() - 1, edit.start()).equals("-")
					? "(" + literal + ")" : literal;
			addBtn("= " + literal, CarbonIcons.CALCULATOR, "sel-accent", () -> {
				if (area.isEditable() && selection.equals(area.getSelection()) && raw.equals(area.getSelectedText()))
					replaceSelection(area, new IndexRange(edit.start(), edit.end()), replacement, "folded expression → " + literal);
			});
		} else {
			addBtn("= " + literal, CarbonIcons.COPY, "sel-accent", () -> {
				ClipboardUtil.copyString(literal);
				hide();
			});
		}
		addSep();
		addMoreButton(area, selection, null, expression, startPara, endPara);
		return true;
	}

	@Nullable
	private AstResolveResult resolveForgiving(@Nonnull CodeArea area, @Nonnull IndexRange sel, @Nonnull String clean) {
		int start = sel.getStart();
		int end = sel.getEnd();
		AstResolveResult res = support.resolvePosition(start);
		if (res != null)
			return res;
		if (end > start + 1) {
			res = support.resolvePosition((start + end) / 2);
			if (res != null)
				return res;
		}
		// Skip leading whitespace/punctuation inside the selection and retry.
		int offset = 0;
		String selected = area.getSelectedText();
		while (offset < selected.length() && !Character.isJavaIdentifierStart(selected.charAt(offset)))
			offset++;
		if (offset < selected.length())
			return support.resolvePosition(start + offset);
		return null;
	}

	private boolean isBooleanMethodAt(@Nonnull CodeArea area, int paragraph) {
		for (int i = paragraph; i >= Math.max(0, paragraph - 30); i--) {
			String line = area.getParagraph(i).getText();
			if (line.contains("boolean ") && line.contains("("))
				return true;
			if (line.contains("void ") && line.contains("("))
				return false;
		}
		return false;
	}

	private void addMoreButton(@Nonnull CodeArea area, @Nonnull IndexRange sel, @Nullable PathNode<?> path,
	                           @Nonnull String label, int startPara, int endPara) {
		Button more = new Button();
		more.setFocusTraversable(false);
		more.getStyleClass().addAll("sel-btn", "sel-more");
		VBox dots = new VBox(2.2, new Circle(1.2), new Circle(1.2), new Circle(1.2));
		dots.setStyle("-fx-alignment: center;");
		for (Node n : dots.getChildren())
			((Circle) n).setFill(javafx.scene.paint.Color.web("#b0b5bf"));
		more.setGraphic(dots);
		more.setOnAction(e -> {
			if (moreMenu != null && moreMenu.isShowing()) {
				moreMenu.hide();
				return;
			}
			moreMenu = buildOverflowMenu(area, sel, path, label, startPara, endPara);
			Bounds b = more.localToScreen(more.getBoundsInLocal());
			if (b != null)
				moreMenu.show(more, b.getMinX(), b.getMaxY() + 4);
		});
		bar.getChildren().add(more);
	}

	@Nonnull
	private ContextMenu buildOverflowMenu(@Nonnull CodeArea area, @Nonnull IndexRange sel, @Nullable PathNode<?> path,
	                                      @Nonnull String label, int startPara, int endPara) {
		ContextMenu menu = new ContextMenu();
		menu.setAutoHide(true);
		menu.setHideOnEscape(true);

		addHeader(menu, "Analysis");
		if (area.isEditable()) {
			menu.getItems().add(item("Plug in constants…", CarbonIcons.CONNECT, () -> {
				Bounds b = resolveSelectionBounds(area, sel);
				if (b != null) {
					String targetExpr = stripEdgePunct(area.getSelectedText());
					if (targetExpr.isEmpty())
						targetExpr = area.getParagraph(startPara).getText().trim();
					plugPopup.show(area, b, targetExpr, startPara, support.getUnit(), support.getResolver(), this::notifyPatched);
				}
			}));
		}
		if (path instanceof ClassPathNode cp) {
			menu.getItems().add(item("Find usages", CarbonIcons.CODE_REFERENCE, () -> actions.findClassUsages(cp.getValue().getName())));
		} else if (path instanceof ClassMemberPathNode cmp) {
			menu.getItems().add(item("Find usages", CarbonIcons.CODE_REFERENCE, () -> {
				String owner = cmp.getParent() != null ? cmp.getParent().getValue().getName() : "";
				actions.findMemberUsages(owner, cmp.getValue().getName(), cmp.getValue().getDescriptor());
			}));
			menu.getItems().add(item("Inspect bytecode", CarbonIcons.TERMINAL, () -> {
				try {
					actions.openAssembler(cmp);
				} catch (IncompletePathException ignored) {}
			}));
		} else {
			menu.getItems().add(item("Inspect enclosing bytecode", CarbonIcons.TERMINAL, () -> {
				PathNode<?> enclosing = support.getEnclosingDeclarationPath(sel.getStart(), true);
				if (enclosing != null) {
					try {
						actions.openAssembler(enclosing);
					} catch (IncompletePathException ignored) {}
				}
			}));
		}

		menu.getItems().add(new SeparatorMenuItem());
		addHeader(menu, "Edit");
		if (path != null)
			menu.getItems().add(item("Add / edit note", CarbonIcons.ADD_COMMENT, () -> actions.openCommentEditing(path)));
		if (area.isEditable() && path instanceof ClassMemberPathNode cmp && cmp.getValue() instanceof MethodMember method) {
			Type ret = Type.getMethodType(method.getDescriptor()).getReturnType();
			if (ret.getSort() == Type.BOOLEAN) {
				menu.getItems().add(item("Stub: return true;", CarbonIcons.CHECKMARK,
						() -> stubMethodInEditor(area, method.getName(), "return true;", "stub " + method.getName() + "() → true")));
				menu.getItems().add(item("Stub: return false;", CarbonIcons.CLOSE,
						() -> stubMethodInEditor(area, method.getName(), "return false;", "stub " + method.getName() + "() → false")));
			} else if (ret.getSort() == Type.VOID) {
				menu.getItems().add(item("Stub: no-op (return;)", CarbonIcons.CIRCLE_DASH,
						() -> stubMethodInEditor(area, method.getName(), "return;", "no-op " + method.getName() + "()")));
			} else if (ret.getSort() == Type.OBJECT || ret.getSort() == Type.ARRAY) {
				menu.getItems().add(item("Stub: return null;", CarbonIcons.CIRCLE_DASH,
						() -> stubMethodInEditor(area, method.getName(), "return null;", "stub " + method.getName() + "() → null")));
			} else {
				menu.getItems().add(item("Stub: return 0;", CarbonIcons.CIRCLE_DASH,
						() -> stubMethodInEditor(area, method.getName(), "return 0;", "stub " + method.getName() + "() → 0")));
			}
			menu.getItems().add(item("Stub: throw Unsupported", CarbonIcons.WARNING,
					() -> stubMethodInEditor(area, method.getName(), "throw new UnsupportedOperationException(\"Stubbed\");", "stub " + method.getName() + "() → throw")));
		}
		if (area.isEditable())
			menu.getItems().add(item("No-op line(s) (//)", CarbonIcons.CIRCLE_DASH, () -> commentLines(area, startPara, endPara)));
		menu.getItems().add(item("Copy selection", CarbonIcons.COPY, () -> ClipboardUtil.copyString(area.getSelectedText())));
		return menu;
	}

	private void addHeader(@Nonnull ContextMenu menu, @Nonnull String text) {
		Label header = new Label(text);
		header.setStyle("-fx-font-size: 10px; -fx-font-weight: bold; -fx-text-fill: #7f8594; -fx-padding: 3 8 2 8;");
		CustomMenuItem item = new CustomMenuItem(header, false);
		menu.getItems().add(item);
	}

	@Nonnull
	private MenuItem item(@Nonnull String text, @Nonnull CarbonIcons icon, @Nonnull Runnable action) {
		MenuItem mi = new MenuItem(text, new FontIconView(icon, 14));
		mi.setOnAction(e -> {
			hide();
			action.run();
		});
		return mi;
	}

	private void addBtn(@Nonnull String text, @Nullable CarbonIcons icon, @Nullable String styleClass, @Nonnull Runnable action) {
		Button btn = icon == null ? new Button(text) : new Button(text, new FontIconView(icon, 13));
		btn.setFocusTraversable(false);
		btn.getStyleClass().add("sel-btn");
		if (styleClass != null)
			btn.getStyleClass().add(styleClass);
		btn.setOnAction(e -> action.run());
		bar.getChildren().add(btn);
	}

	private void addChip(@Nonnull String text) {
		Label chip = new Label(text);
		chip.getStyleClass().add("sel-summary");
		bar.getChildren().add(chip);
	}

	private void addSep() {
		Region sep = new Region();
		sep.getStyleClass().add("sel-sep");
		bar.getChildren().add(sep);
	}

	private void replaceSelection(@Nonnull CodeArea area, @Nonnull IndexRange sel, @Nonnull String replacement, @Nonnull String summary) {
		area.replaceText(sel.getStart(), sel.getEnd(), replacement);
		notifyPatched(summary);
		hide();
	}

	private void replaceLine(@Nonnull CodeArea area, int paragraph, @Nonnull String replacement, @Nonnull String summary) {
		int start = area.getAbsolutePosition(paragraph, 0);
		int end = start + area.getParagraph(paragraph).length();
		area.replaceText(start, end, replacement);
		notifyPatched(summary);
		hide();
	}

	private void replaceInLine(@Nonnull CodeArea area, int paragraph, @Nonnull String target, @Nonnull String replacement, @Nonnull String summary) {
		String line = area.getParagraph(paragraph).getText();
		int idx = line.indexOf(target);
		if (idx < 0)
			return;
		int start = area.getAbsolutePosition(paragraph, idx);
		area.replaceText(start, start + target.length(), replacement);
		notifyPatched(summary);
		hide();
	}

	private void commentLines(@Nonnull CodeArea area, int startPara, int endPara) {
		StringBuilder replacement = new StringBuilder();
		for (int i = startPara; i <= endPara; i++) {
			String line = area.getParagraph(i).getText();
			String trimmed = line.stripLeading();
			String indent = line.substring(0, line.length() - trimmed.length());
			if (!trimmed.isEmpty() && !trimmed.startsWith("//"))
				replacement.append(indent).append("// [no-op] ").append(trimmed);
			else
				replacement.append(line);
			if (i < endPara)
				replacement.append('\n');
		}
		int start = area.getAbsolutePosition(startPara, 0);
		int end = area.getAbsolutePosition(endPara, area.getParagraph(endPara).length());
		area.replaceText(start, end, replacement.toString());
		notifyPatched("no-op " + (endPara - startPara + 1) + " line(s)");
		hide();
	}

	private void removeLines(@Nonnull CodeArea area, int startPara, int endPara) {
		int start = area.getAbsolutePosition(startPara, 0);
		int end = endPara + 1 < area.getParagraphs().size()
				? area.getAbsolutePosition(endPara + 1, 0)
				: area.getAbsolutePosition(endPara, area.getParagraph(endPara).length());
		area.replaceText(start, end, "");
		notifyPatched("removed " + (endPara - startPara + 1) + " line(s)");
		hide();
	}

	/**
	 * Stubs a method declaration by inserting {@code returnStmt} right inside {@code {} and
	 * {@code //}-commenting out the existing unreachable body statements while preserving indentation.
	 */
	private void stubMethodInEditor(@Nonnull CodeArea area, @Nonnull String methodName, @Nonnull String returnStmt, @Nonnull String summary) {
		String text = area.getText();
		String[] lines = text.split("\n", -1);
		Pattern decl = Pattern.compile("\\b" + Pattern.quote(methodName) + "\\s*\\([^)]*\\)\\s*\\{");
		int openIdx = -1;
		for (int i = 0; i < lines.length; i++) {
			if (decl.matcher(lines[i]).find()) {
				openIdx = i;
				break;
			}
		}
		if (openIdx < 0)
			return;
		int depth = 0;
		int closeIdx = -1;
		for (int i = openIdx; i < lines.length; i++) {
			String line = lines[i];
			for (int c = 0; c < line.length(); c++) {
				char ch = line.charAt(c);
				if (ch == '{') depth++;
				else if (ch == '}') depth--;
			}
			if (depth == 0) {
				closeIdx = i;
				break;
			}
		}
		if (closeIdx <= openIdx)
			return;

		String openIndent = leadingIndent(lines[openIdx]);
		String bodyIndent = openIndent + "    ";
		StringBuilder sb = new StringBuilder();
		sb.append(bodyIndent).append(returnStmt).append(" // stubbed\n");
		for (int i = openIdx + 1; i < closeIdx; i++) {
			String line = lines[i];
			String trimmed = line.trim();
			if (trimmed.isEmpty() || trimmed.startsWith("//"))
				sb.append(line);
			else
				sb.append(leadingIndent(line)).append("// ").append(trimmed);
			if (i < closeIdx - 1)
				sb.append('\n');
		}
		int start = area.getAbsolutePosition(openIdx + 1, 0);
		int end = area.getAbsolutePosition(closeIdx, 0);
		if (closeIdx == openIdx + 1)
			area.insertText(start, sb.toString());
		else
			area.replaceText(start, end, sb.toString() + "\n");
		notifyPatched(summary);
		hide();
	}

	private void notifyPatched(@Nonnull String summary) {
		if (onPatchListener != null)
			onPatchListener.accept(summary);
		support.scheduleAstParse();
	}

	@Nonnull
	private static String leadingIndent(@Nonnull String line) {
		int i = 0;
		while (i < line.length() && Character.isWhitespace(line.charAt(i))) i++;
		return line.substring(0, i);
	}

	@Nonnull
	private static String stripEdgePunct(@Nonnull String s) {
		return s.trim().replaceAll("^[\\s;{},]+|[\\s;{},]+$", "");
	}

	@Nonnull
	private static String invertBoolean(@Nonnull String expr) {
		String t = stripEdgePunct(expr);
		if (t.equals("true")) return "false";
		if (t.equals("false")) return "true";
		if (t.startsWith("!(") && t.endsWith(")")) return t.substring(2, t.length() - 1);
		if (t.startsWith("!") && t.length() > 1 && Character.isJavaIdentifierPart(t.charAt(1))) return t.substring(1);
		return "!(" + t + ")";
	}

	@Nullable
	private static String tryDecodeBase64(@Nonnull String quoted) {
		Matcher m = B64_STRING.matcher(quoted);
		if (!m.matches())
			return null;
		try {
			byte[] decoded = Base64.getDecoder().decode(m.group(1));
			String s = new String(decoded, StandardCharsets.UTF_8);
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				if (c < 0x20 || c > 0x7E || c == '"' || c == '\\')
					return null;
			}
			return s;
		} catch (IllegalArgumentException ignored) {
			return null;
		}
	}
}
