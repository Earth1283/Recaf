package software.coley.recaf.ui.control.richtext.codelens;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;

/**
 * CodeLens header item rendered directly above a declaration line in an {@link software.coley.recaf.ui.control.richtext.Editor}.
 *
 * @param line
 * 		1-indexed line number of the declaration.
 * @param indentColumn
 * 		0-indexed column where the declaration text begins (for horizontal alignment).
 * @param kind
 * 		Category of CodeLens item.
 * @param text
 * 		Display text.
 * @param onClick
 * 		Optional action invoked when the user clicks the header item.
 */
public record CodeLensItem(int line, int indentColumn, @Nonnull Kind kind, @Nonnull String text,
                           @Nullable Runnable onClick) implements Comparable<CodeLensItem> {
	/**
	 * @param newLine
	 * 		New 1-indexed line number.
	 *
	 * @return Copy with updated line number.
	 */
	@Nonnull
	public CodeLensItem withLine(int newLine) {
		return new CodeLensItem(newLine, indentColumn, kind, text, onClick);
	}

	@Override
	public int compareTo(@Nonnull CodeLensItem o) {
		int cmp = Integer.compare(line, o.line);
		if (cmp != 0)
			return cmp;
		cmp = kind.compareTo(o.kind);
		if (cmp != 0)
			return cmp;
		return text.compareTo(o.text);
	}

	/**
	 * CodeLens item category used for ordering and CSS styling.
	 */
	public enum Kind {
		REFERENCE("codelens-reference"),
		COMMENT("codelens-comment");

		private final String styleClass;

		Kind(@Nonnull String styleClass) {
			this.styleClass = styleClass;
		}

		/**
		 * @return CSS style class for this CodeLens kind.
		 */
		@Nonnull
		public String getStyleClass() {
			return styleClass;
		}
	}
}
