package software.coley.recaf.ui.control.richtext.inlay;

import jakarta.annotation.Nonnull;

/**
 * Inlay hint item rendered inline after a source line in an {@link software.coley.recaf.ui.control.richtext.Editor}.
 *
 * @param line
 * 		1-indexed line number.
 * @param column
 * 		0-indexed character column on the line where the hint originates.
 * @param kind
 * 		Category of inlay hint for styling.
 * @param text
 * 		Compact text to display.
 */
public record InlayHint(int line, int column, @Nonnull Kind kind, @Nonnull String text) implements Comparable<InlayHint> {
	/**
	 * @param newLine
	 * 		New 1-indexed line number.
	 *
	 * @return Copy with updated line number.
	 */
	@Nonnull
	public InlayHint withLine(int newLine) {
		return new InlayHint(newLine, column, kind, text);
	}

	@Override
	public int compareTo(@Nonnull InlayHint o) {
		int cmp = Integer.compare(line, o.line);
		if (cmp != 0)
			return cmp;
		cmp = Integer.compare(column, o.column);
		if (cmp != 0)
			return cmp;
		cmp = kind.compareTo(o.kind);
		if (cmp != 0)
			return cmp;
		return text.compareTo(o.text);
	}

	/**
	 * Hint category used for CSS styling.
	 */
	public enum Kind {
		PARAMETER("inlay-hint-parameter"),
		TYPE("inlay-hint-type"),
		SYNTHETIC("inlay-hint-synthetic"),
		LITERAL("inlay-hint-literal");

		private final String styleClass;

		Kind(@Nonnull String styleClass) {
			this.styleClass = styleClass;
		}

		/**
		 * @return CSS style class for this hint kind.
		 */
		@Nonnull
		public String getStyleClass() {
			return styleClass;
		}
	}
}
