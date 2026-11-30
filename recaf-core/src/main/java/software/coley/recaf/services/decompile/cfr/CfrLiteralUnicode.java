package software.coley.recaf.services.decompile.cfr;

import jakarta.annotation.Nonnull;

/**
 * Reveals visible Unicode characters in literals emitted by CFR's ASCII output mode.
 */
final class CfrLiteralUnicode {
	private CfrLiteralUnicode() {}

	@Nonnull
	static String reveal(@Nonnull String source) {
		if (source.indexOf("\\u") < 0)
			return source;

		StringBuilder output = null;
		int copied = 0;
		for (int index = 0; index < source.length(); ) {
			char ch = source.charAt(index);
			if (ch == '/' && source.startsWith("//", index)) {
				do {
					index++;
				} while (index < source.length() && !isLineBreak(source.charAt(index)));
				continue;
			}
			if (ch == '/' && source.startsWith("/*", index)) {
				int end = source.indexOf("*/", index + 2);
				if (end < 0)
					break;
				index = end + 2;
				continue;
			}
			if (ch != '"' && ch != '\'') {
				index++;
				continue;
			}

			String delimiter = ch == '\'' ? "'" : source.startsWith("\"\"\"", index) ? "\"\"\"" : "\"";
			int start = index + delimiter.length();
			int end = literalEnd(source, start, delimiter);
			if (end < 0)
				break;
			for (int offset = start; offset < end; ) {
				int escape = offset++;
				if (source.charAt(escape) != '\\')
					continue;
				int codePoint = escapedCodeUnit(source, escape, end);
				if (codePoint < 0) {
					// Skip an escaped backslash together with its partner, so "\\u1234" stays literal text.
					offset = escape + 2;
					continue;
				}
				offset = escape + 6;
				if (Character.isHighSurrogate((char) codePoint)) {
					int low = escapedCodeUnit(source, offset, end);
					if (low >= 0 && Character.isLowSurrogate((char) low)) {
						codePoint = Character.toCodePoint((char) codePoint, (char) low);
						offset += 6;
					}
				}
				if (isVisible(codePoint)) {
					if (output == null)
						output = new StringBuilder(source.length());
					output.append(source, copied, escape).appendCodePoint(codePoint);
					copied = offset;
				}
			}
			index = end + delimiter.length();
		}
		return output == null ? source : output.append(source, copied, source.length()).toString();
	}

	private static int literalEnd(@Nonnull String source, int start, @Nonnull String delimiter) {
		for (int index = start; index < source.length(); index++) {
			char ch = source.charAt(index);
			if (ch == delimiter.charAt(0) && source.startsWith(delimiter, index))
				return index;
			if (delimiter.length() == 1 && isLineBreak(ch))
				break;
			if (ch == '\\')
				index++;
		}
		return -1;
	}

	private static boolean isLineBreak(char ch) {
		return ch == '\n' || ch == '\r';
	}

	private static int escapedCodeUnit(@Nonnull String source, int offset, int end) {
		if (end - offset < 6 || source.charAt(offset) != '\\' || source.charAt(offset + 1) != 'u')
			return -1;
		int value = 0;
		for (int index = offset + 2; index < offset + 6; index++) {
			char ch = source.charAt(index);
			int digit = ch < 0x80 ? Character.digit(ch, 16) : -1;
			if (digit < 0)
				return -1;
			value = (value << 4) | digit;
		}
		return value;
	}

	private static boolean isVisible(int codePoint) {
		// Keep ASCII escapes, including delimiters, backslashes and newlines, as CFR emitted them.
		if (codePoint < 0x80)
			return false;
		return switch (Character.getType(codePoint)) {
			case Character.UNASSIGNED, Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE,
			     Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> false;
			default -> !isInvisible(codePoint);
		};
	}

	private static boolean isInvisible(int codePoint) {
		// Assigned Default_Ignorable_Code_Point values not covered by the general categories above,
		// plus the braille blank. See https://www.unicode.org/Public/16.0.0/ucd/DerivedCoreProperties.txt
		return codePoint == 0x034F
				|| (codePoint >= 0x115F && codePoint <= 0x1160)
				|| (codePoint >= 0x17B4 && codePoint <= 0x17B5)
				|| (codePoint >= 0x180B && codePoint <= 0x180F)
				|| codePoint == 0x2800
				|| codePoint == 0x3164
				|| (codePoint >= 0xFE00 && codePoint <= 0xFE0F)
				|| codePoint == 0xFFA0
				|| (codePoint >= 0xE0100 && codePoint <= 0xE01EF);
	}
}
