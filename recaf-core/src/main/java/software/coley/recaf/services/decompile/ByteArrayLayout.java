package software.coley.recaf.services.decompile;

import java.util.regex.Pattern;

/** Wraps long decimal byte initializers from CFR and packs Vineflower's one-byte-per-line output. */
final class ByteArrayLayout {
	private static final String PREFIX = "new byte[]{";
	private static final Pattern BYTE = Pattern.compile("\\s*(-?[0-9]{1,3})\\s*[,}]");
	private static final int COLUMNS = 120;

	private ByteArrayLayout() {}

	static String format(String source) {
		// Unicode escapes can change token boundaries before lexing. Leave ambiguous input alone.
		if (!source.contains(PREFIX) || source.contains("\\u") || source.contains("\"\"\"")) return source;
		String newline = source.contains("\r\n") ? "\r\n" : "\n";
		StringBuilder out = null;
		var matcher = BYTE.matcher(source);
		int copied = 0, line = 0, scanned = 0;
		for (int i = 0; i < source.length(); i++) {
			char ch = source.charAt(i);
			if (ch == '"' || ch == '\'') {
				while (++i < source.length() && source.charAt(i) != ch)
					if (source.charAt(i) == '\\') i++;
			} else if (source.startsWith("//", i)) {
				i = source.indexOf('\n', i);
				if (i < 0) break;
			} else if (source.startsWith("/*", i)) {
				i = source.indexOf("*/", i + 2);
				if (i < 0) break;
				i++;
			} else if (ch == 'n' && source.startsWith(PREFIX, i)) {
				int start = i + PREFIX.length();
				int end = start;
				while (matcher.region(end, source.length()).lookingAt()) {
					end = matcher.end();
					if (source.charAt(end - 1) == '}') break;
				}
				if (end - start < COLUMNS || source.charAt(end - 1) != '}') continue;
				// Scan each prefix once, even if many arrays share a long source line.
				while (scanned < i)
					if (source.charAt(scanned++) == '\n') line = scanned;
				int first = line;
				while (first < i && first - line <= 80 && Character.isWhitespace(source.charAt(first))) first++;
				if (first - line > 80) continue;

				String indent = source.substring(line, first);
				if (out == null) out = new StringBuilder(source.length());
				out.append(source, copied, start);
				int column = COLUMNS;
				for (int at = start; at < end; at = matcher.end()) {
					matcher.region(at, end).lookingAt();
					String value = matcher.group(1);
					if (column + value.length() + 2 > COLUMNS) {
						out.append(newline).append(indent).append("    ");
						column = indent.length() + 4;
					} else {
						out.append(' ');
						column++;
					}
					out.append(value);
					if (matcher.end() < end) out.append(',');
					column += value.length() + 1;
				}
				out.append(newline).append(indent).append('}');
				copied = end;
				i = end - 1;
			}
		}
		return out == null ? source : out.append(source, copied, source.length()).toString();
	}
}
