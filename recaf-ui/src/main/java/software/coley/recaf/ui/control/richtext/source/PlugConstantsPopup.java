package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import javafx.geometry.Bounds;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Popup;
import javafx.stage.PopupWindow;
import javafx.stage.Screen;
import org.fxmisc.richtext.CodeArea;
import software.coley.recaf.services.source.ResolverAdapter;
import software.coley.recaf.ui.control.richtext.VariableValueHover;
import software.coley.sourcesolver.model.CompilationUnitModel;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compact, low-weight popup for propagating known constants and user-supplied what-if values
 * into selected Java expressions, {@code if}/{@code while}/{@code switch} headers, {@code return}
 * statements, or method bodies. Original lines are preserved as {@code //} comments underneath on Apply.
 */
public final class PlugConstantsPopup {
	private static final Pattern IDENT = Pattern.compile("\\b([A-Za-z_][\\w$]*)\\b");
	private static final Pattern B64_CALL = Pattern.compile("Base64\\.getDecoder\\(\\)\\.decode\\(\"([A-Za-z0-9+/=]+)\"\\)");
	private static final Set<String> KEYWORDS = Set.of(
			"if", "else", "while", "for", "switch", "case", "return", "new", "this", "super", "null", "true", "false",
			"int", "long", "double", "float", "boolean", "byte", "short", "char", "void", "var", "final", "static",
			"public", "private", "protected", "class", "instanceof", "throw", "try", "catch", "finally"
	);

	private final Popup popup = new Popup();

	public PlugConstantsPopup() {
		popup.setAutoHide(true);
		popup.setAutoFix(false);
		popup.setAnchorLocation(PopupWindow.AnchorLocation.CONTENT_TOP_LEFT);
		popup.setHideOnEscape(true);
	}

	public void hide() {
		popup.hide();
	}

	/**
	 * Opens the compact constant-propagation drawer anchored near {@code bounds}.
	 */
	public void show(@Nonnull CodeArea area,
	                 @Nonnull Bounds bounds,
	                 @Nonnull String expression,
	                 int paragraph,
	                 @Nullable CompilationUnitModel unit,
	                 @Nullable ResolverAdapter resolver,
	                 @Nonnull Consumer<String> onPatched) {
		List<Binding> bindings = collectBindings(expression, paragraph, area, unit, resolver);

		VBox root = new VBox(6);
		root.getStyleClass().add("plug-popup");

		Label title = new Label("Plug in constants");
		title.getStyleClass().add("plug-title");
		root.getChildren().add(title);

		Label preview = new Label();
		preview.getStyleClass().add("plug-preview");
		preview.setWrapText(true);
		preview.setMaxWidth(340);

		Label missingLabel = new Label();
		missingLabel.getStyleClass().add("plug-missing");
		missingLabel.setWrapText(true);
		missingLabel.setMaxWidth(340);

		Runnable refreshPreview = () -> {
			PreviewResult pv = computePreview(expression, bindings);
			preview.setText(pv.result() == null ? pv.substituted() : pv.substituted() + "   = " + pv.result());
			if (pv.missing().isEmpty()) {
				missingLabel.setVisible(false);
				missingLabel.setManaged(false);
			} else {
				missingLabel.setText("Still needed: " + String.join(", ", pv.missing()));
				missingLabel.setVisible(true);
				missingLabel.setManaged(true);
			}
		};

		VBox list = new VBox(4);
		if (bindings.isEmpty()) {
			Label empty = new Label("No variable operands detected in selection.");
			empty.getStyleClass().add("plug-tag");
			list.getChildren().add(empty);
		} else {
			for (Binding b : bindings) {
				CheckBox chk = new CheckBox();
				chk.setSelected(b.enabled);
				Label name = new Label(b.name);
				name.getStyleClass().add("plug-name");
				Label eq = new Label("=");
				eq.getStyleClass().add("plug-eq");
				TextField field = new TextField(b.value);
				field.getStyleClass().add("plug-input");
				HBox.setHgrow(field, Priority.ALWAYS);
				Label tag = new Label(b.proven ? "const" : "needed");
				tag.getStyleClass().addAll("plug-tag", b.proven ? "plug-tag-const" : "plug-tag-needed");

				chk.selectedProperty().addListener((o, ov, nv) -> {
					b.enabled = nv;
					refreshPreview.run();
				});
				field.textProperty().addListener((o, ov, nv) -> {
					b.value = nv;
					if (!nv.isBlank() && !chk.isSelected())
						chk.setSelected(true);
					refreshPreview.run();
				});

				HBox row = new HBox(6, chk, name, eq, field, tag);
				row.setAlignment(Pos.CENTER_LEFT);
				list.getChildren().add(row);
			}
		}

		refreshPreview.run();

		Button cancel = new Button("Cancel");
		cancel.setOnAction(e -> hide());
		Button apply = new Button("Apply");
		apply.getStyleClass().add("plug-apply");
		apply.setOnAction(e -> {
			PreviewResult pv = computePreview(expression, bindings);
			String replacement = pv.result() != null ? pv.result() : pv.substituted();
			applyToLine(area, paragraph, expression, replacement, onPatched);
			hide();
		});

		HBox foot = new HBox(6, cancel, apply);
		foot.setAlignment(Pos.CENTER_RIGHT);

		root.getChildren().addAll(list, preview, missingLabel, foot);
		popup.getContent().setAll(root);
		popup.show(area, bounds.getMinX(), bounds.getMaxY() + 6);
		root.applyCss();
		root.layout();
		popup.sizeToScene();
		double w = root.getLayoutBounds().getWidth() > 0 ? root.getLayoutBounds().getWidth() : root.prefWidth(-1);
		double h = root.getLayoutBounds().getHeight() > 0 ? root.getLayoutBounds().getHeight() : root.prefHeight(-1);
		var screens = Screen.getScreensForRectangle(bounds.getMinX(), bounds.getMinY(),
				Math.max(1, bounds.getWidth()), Math.max(1, bounds.getHeight()));
		Rectangle2D screenBounds = (screens.isEmpty() ? Screen.getPrimary() : screens.getFirst()).getVisualBounds();
		double x = Math.clamp(bounds.getMinX(), screenBounds.getMinX() + 8,
				Math.max(screenBounds.getMinX() + 8, screenBounds.getMaxX() - w - 8));
		double y = bounds.getMaxY() + 6;
		if (y + h > screenBounds.getMaxY() - 8)
			y = Math.max(screenBounds.getMinY() + 8, bounds.getMinY() - h - 6);
		popup.setAnchorX(x);
		popup.setAnchorY(y);
	}

	@Nonnull
	private List<Binding> collectBindings(@Nonnull String expression,
	                                      int paragraph,
	                                      @Nonnull CodeArea area,
	                                      @Nullable CompilationUnitModel unit,
	                                      @Nullable ResolverAdapter resolver) {
		List<Binding> out = new ArrayList<>();
		Set<String> seen = new LinkedHashSet<>();
		int lineStart = area.getAbsolutePosition(paragraph, 0);
		String lineText = area.getParagraph(paragraph).getText();
		int exprOffset = Math.max(0, lineText.indexOf(expression));

		Matcher m = IDENT.matcher(expression);
		while (m.find() && out.size() < 6) {
			String name = m.group(1);
			if (KEYWORDS.contains(name) || !seen.add(name))
				continue;
			// Skip method calls immediately followed by '('
			int after = m.end();
			while (after < expression.length() && Character.isWhitespace(expression.charAt(after))) after++;
			if (after < expression.length() && expression.charAt(after) == '(')
				continue;

			String resolvedVal = null;
			if (unit != null) {
				int docPos = lineStart + exprOffset + m.start();
				VariableValueHover.Preview preview = JavaVariableValues.resolve(unit, resolver, docPos);
				if (preview != null && !preview.value().isBlank())
					resolvedVal = preview.value();
			}
			boolean proven = resolvedVal != null;
			out.add(new Binding(name, proven ? resolvedVal : "", proven, proven));
		}
		return out;
	}

	@Nonnull
	static PreviewResult computePreview(@Nonnull String expression, @Nonnull List<Binding> bindings) {
		String out = expression;
		List<String> missing = new ArrayList<>();
		for (Binding b : bindings) {
			if (b.enabled && !b.value.isBlank()) {
				out = out.replaceAll("\\b" + Pattern.quote(b.name) + "\\b", Matcher.quoteReplacement(b.value.trim()));
			} else {
				missing.add(b.name);
			}
		}
		String result = missing.isEmpty() ? tryEvaluate(out) : null;
		return new PreviewResult(out, result, missing);
	}

	@Nullable
	private static String tryEvaluate(@Nonnull String expr) {
		String t = expr.trim();
		Matcher b64 = B64_CALL.matcher(t);
		if (b64.matches()) {
			try {
				return "\"" + new String(Base64.getDecoder().decode(b64.group(1)), StandardCharsets.UTF_8) + "\"";
			} catch (IllegalArgumentException ignored) {}
		}
		// Evaluate safe pure integer/bitwise arithmetic without invoking a scripting engine.
		if (t.matches("[0-9xXa-fA-F\\s+\\-*/%^&|()]+") && t.chars().anyMatch(Character::isDigit)) {
			try {
				long val = SafeIntEval.eval(t);
				if (t.contains("0x") || t.contains("0X") || t.contains("^") || t.contains("&") || t.contains("|"))
					return "0x" + Long.toHexString(val & 0xFFFF_FFFFL).toUpperCase();
				return String.valueOf(val);
			} catch (IllegalArgumentException ignored) {}
		}
		return null;
	}

	private void applyToLine(@Nonnull CodeArea area, int paragraph, @Nonnull String expression,
	                         @Nonnull String replacement, @Nonnull Consumer<String> onPatched) {
		String line = area.getParagraph(paragraph).getText();
		int idx = line.indexOf(expression);
		if (idx < 0)
			return;
		int ws = 0;
		while (ws < line.length() && Character.isWhitespace(line.charAt(ws))) ws++;
		String indent = line.substring(0, ws);
		String origTrim = line.substring(ws);
		String updated = line.substring(0, idx) + replacement + line.substring(idx + expression.length())
				+ "\n" + indent + "// " + origTrim;
		int start = area.getAbsolutePosition(paragraph, 0);
		int end = start + line.length();
		area.replaceText(start, end, updated);
		onPatched.accept("plugged constants → " + replacement);
	}

	static final class Binding {
		final String name;
		String value;
		final boolean proven;
		boolean enabled;

		Binding(@Nonnull String name, @Nonnull String value, boolean proven, boolean enabled) {
			this.name = name;
			this.value = value;
			this.proven = proven;
			this.enabled = enabled;
		}
	}

	record PreviewResult(@Nonnull String substituted, @Nullable String result, @Nonnull List<String> missing) {}

	/** Minimal recursive-descent evaluator for constant integer/bitwise expressions (no external engine). */
	private static final class SafeIntEval {
		private final String s;
		private int pos;

		private SafeIntEval(String s) {
			this.s = s;
		}

		static long eval(String s) {
			SafeIntEval e = new SafeIntEval(s);
			long v = e.parseOr();
			e.skipWs();
			if (e.pos != e.s.length())
				throw new IllegalArgumentException("Trailing chars");
			return v;
		}

		private void skipWs() {
			while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
		}

		private long parseOr() {
			long v = parseXor();
			while (true) {
				skipWs();
				if (pos < s.length() && s.charAt(pos) == '|') { pos++; v |= parseXor(); }
				else return v;
			}
		}

		private long parseXor() {
			long v = parseAnd();
			while (true) {
				skipWs();
				if (pos < s.length() && s.charAt(pos) == '^') { pos++; v ^= parseAnd(); }
				else return v;
			}
		}

		private long parseAnd() {
			long v = parseAdd();
			while (true) {
				skipWs();
				if (pos < s.length() && s.charAt(pos) == '&') { pos++; v &= parseAdd(); }
				else return v;
			}
		}

		private long parseAdd() {
			long v = parseMul();
			while (true) {
				skipWs();
				if (pos < s.length() && s.charAt(pos) == '+') { pos++; v += parseMul(); }
				else if (pos < s.length() && s.charAt(pos) == '-') { pos++; v -= parseMul(); }
				else return v;
			}
		}

		private long parseMul() {
			long v = parseUnary();
			while (true) {
				skipWs();
				if (pos < s.length() && s.charAt(pos) == '*') { pos++; v *= parseUnary(); }
				else if (pos < s.length() && s.charAt(pos) == '/') {
					pos++;
					long d = parseUnary();
					if (d == 0) throw new IllegalArgumentException("Division by zero");
					v /= d;
				} else if (pos < s.length() && s.charAt(pos) == '%') {
					pos++;
					long d = parseUnary();
					if (d == 0) throw new IllegalArgumentException("Mod by zero");
					v %= d;
				} else return v;
			}
		}

		private long parseUnary() {
			skipWs();
			if (pos < s.length() && s.charAt(pos) == '-') { pos++; return -parseUnary(); }
			if (pos < s.length() && s.charAt(pos) == '+') { pos++; return parseUnary(); }
			if (pos < s.length() && s.charAt(pos) == '~') { pos++; return ~parseUnary(); }
			if (pos < s.length() && s.charAt(pos) == '(') {
				pos++;
				long v = parseOr();
				skipWs();
				if (pos >= s.length() || s.charAt(pos) != ')') throw new IllegalArgumentException("Unclosed paren");
				pos++;
				return v;
			}
			int start = pos;
			while (pos < s.length() && (Character.isLetterOrDigit(s.charAt(pos)) || s.charAt(pos) == '_')) pos++;
			if (start == pos) throw new IllegalArgumentException("Expected number");
			String tok = s.substring(start, pos).replace("_", "");
			if (tok.startsWith("0x") || tok.startsWith("0X"))
				return Long.parseUnsignedLong(tok.substring(2), 16);
			return Long.parseLong(tok);
		}
	}
}
