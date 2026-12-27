package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.fxmisc.richtext.model.StyleSpan;
import org.fxmisc.richtext.model.StyleSpans;
import org.fxmisc.richtext.model.StyleSpansBuilder;
import software.coley.recaf.services.source.ResolverAdapter;
import software.coley.sourcesolver.model.ClassModel;
import software.coley.sourcesolver.model.CompilationUnitModel;
import software.coley.sourcesolver.model.LiteralExpressionModel;
import software.coley.sourcesolver.model.MemberSelectExpressionModel;
import software.coley.sourcesolver.model.MethodInvocationExpressionModel;
import software.coley.sourcesolver.model.MethodModel;
import software.coley.sourcesolver.model.Model;
import software.coley.sourcesolver.model.NameExpressionModel;
import software.coley.sourcesolver.model.NamedModel;
import software.coley.sourcesolver.model.NewClassExpressionModel;
import software.coley.sourcesolver.model.TypeModel;
import software.coley.sourcesolver.model.VariableModel;
import software.coley.sourcesolver.resolve.result.ClassResolution;
import software.coley.sourcesolver.resolve.result.FieldResolution;
import software.coley.sourcesolver.resolve.result.MethodResolution;
import software.coley.sourcesolver.resolve.result.Resolution;
import software.coley.sourcesolver.util.Range;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Overlays AST-backed semantic style classes onto RichTextFX's regex-based syntax spans, giving
 * JetBrains-style differentiation for types, methods, fields, static constants, numbers, and booleans/null
 * without sacrificing fast regex restyling or breaking existing syntax highlighter tests.
 */
public final class JavaSemanticHighlighter {
	public static final String STYLE_TYPE = "java-type";
	public static final String STYLE_METHOD = "java-method";
	public static final String STYLE_FIELD = "java-field";
	public static final String STYLE_CONST_FIELD = "java-const-field";
	public static final String STYLE_BOOL_NULL = "java-bool-null";
	public static final String STYLE_NUMBER = "java-number";

	private static final Set<String> PRESERVED_BASE_STYLES = Set.of(
			"keyword", "string", "annotation", "comment-line", "comment-multi", "comment-javadoc",
			"comment-javadoc-link", "comment-javadoc-tag", "comment-javadoc-name"
	);

	private JavaSemanticHighlighter() {}

	/**
	 * Collect sorted, non-overlapping semantic token spans from a parsed Java AST.
	 *
	 * @param unit
	 * 		Parsed compilation unit.
	 * @param resolver
	 * 		Optional resolver for cross-class field/method/type differentiation.
	 *
	 * @return Sorted non-overlapping list of semantic style spans.
	 */
	@Nonnull
	public static List<SemanticSpan> collect(@Nonnull CompilationUnitModel unit, @Nullable ResolverAdapter resolver) {
		String source = unit.getInputSource();
		int len = source.length();
		List<SemanticSpan> spans = new ArrayList<>();

		unit.visit(model -> {
			switch (model) {
				case ClassModel cls -> {
					NamedModel name = cls.getNameModel();
					if (name != null)
						addRange(spans, name.getRange(), len, STYLE_TYPE);
				}
				case MethodModel method -> {
					Range nameRange = findMethodNameRange(source, method);
					if (nameRange != null)
						addRange(spans, nameRange, len, STYLE_METHOD);
				}
				case VariableModel var -> {
					Range nameRange = JavaVariableUsages.declarationNameRange(source, var);
					if (var.getParent() instanceof ClassModel) {
						boolean isConst = var.getModifiers().getModifiers().contains("static")
								&& var.getModifiers().getModifiers().contains("final");
						addRange(spans, nameRange, len, isConst ? STYLE_CONST_FIELD : STYLE_FIELD);
					}
				}
				case TypeModel type -> {
					if (type.getKind() != TypeModel.Kind.PRIMITIVE) {
						Range r = type.getRange();
						if (!r.isUnknown()) {
							String text = source.substring(Math.max(0, r.begin()), Math.min(len, r.end()));
							if (!"var".equals(text) && !"void".equals(text)) {
								Range simple = extractSimpleIdentifierRange(source, r.begin(), r.end());
								if (simple != null)
									addRange(spans, simple, len, STYLE_TYPE);
							}
						}
					}
				}
				case MethodInvocationExpressionModel call -> {
					Model select = call.getMethodSelect();
					Range r = select.getRange();
					if (!r.isUnknown()) {
						Range simple = extractTrailingIdentifierRange(source, r.begin(), r.end());
						if (simple != null)
							addRange(spans, simple, len, STYLE_METHOD);
					}
				}
				case MemberSelectExpressionModel member -> {
					String name = member.getName();
					Range r = member.getRange();
					if (!r.isUnknown() && !name.isEmpty()) {
						int end = r.end();
						int start = end - name.length();
						if (start >= 0 && end <= len && source.startsWith(name, start)) {
							String style = resolveMemberStyle(resolver, member, start, name);
							if (style != null)
								addRange(spans, start, end, len, style);
						}
					}
				}
				case NameExpressionModel name -> {
					Range r = name.getRange();
					if (!r.isUnknown() && !(name.getParent() instanceof MethodInvocationExpressionModel inv && inv.getMethodSelect() == name)) {
						String style = resolveNameStyle(resolver, name);
						if (style != null)
							addRange(spans, r, len, style);
					}
				}
				case LiteralExpressionModel lit -> {
					Range r = lit.getRange();
					if (!r.isUnknown()) {
						String style = switch (lit.getKind()) {
							case BOOLEAN, NULL -> STYLE_BOOL_NULL;
							case INT, LONG, FLOAT, DOUBLE -> STYLE_NUMBER;
							default -> null;
						};
						if (style != null)
							addRange(spans, r, len, style);
					}
				}
				default -> {}
			}
			return true;
		});

		if (spans.isEmpty())
			return List.of();

		// Prefer more specific (shorter / later-added) spans and deduplicate overlaps cleanly.
		spans.sort(Comparator.comparingInt(SemanticSpan::start)
				.thenComparingInt(SemanticSpan::length));
		List<SemanticSpan> merged = new ArrayList<>(spans.size());
		int lastEnd = 0;
		for (SemanticSpan s : spans) {
			if (s.start() < lastEnd)
				continue;
			merged.add(s);
			lastEnd = s.end();
		}
		return merged;
	}

	/**
	 * Merge semantic AST spans into existing RichTextFX {@link StyleSpans}, preserving keywords,
	 * strings, annotations, and comments from the regex highlighter.
	 */
	@Nonnull
	public static StyleSpans<Collection<String>> merge(@Nonnull StyleSpans<Collection<String>> base,
	                                                   @Nonnull List<SemanticSpan> semanticSpans) {
		if (semanticSpans.isEmpty())
			return base;

		int totalLen = base.length();
		StyleSpansBuilder<Collection<String>> out = new StyleSpansBuilder<>();
		int pos = 0;
		int semIdx = 0;

		for (StyleSpan<Collection<String>> span : base) {
			int spanStart = pos;
			int spanEnd = pos + span.getLength();
			Collection<String> styles = span.getStyle();
			boolean skip = isPreserved(styles);

			if (skip || semIdx >= semanticSpans.size() || semanticSpans.get(semIdx).start() >= spanEnd) {
				out.add(styles, span.getLength());
				pos = spanEnd;
				continue;
			}

			int cursor = spanStart;
			while (semIdx < semanticSpans.size()) {
				SemanticSpan sem = semanticSpans.get(semIdx);
				if (sem.end() <= cursor) {
					semIdx++;
					continue;
				}
				if (sem.start() >= spanEnd)
					break;

				int ovStart = Math.max(cursor, sem.start());
				int ovEnd = Math.min(spanEnd, sem.end());
				if (ovStart > cursor)
					out.add(styles, ovStart - cursor);

				Set<String> combined = new LinkedHashSet<>(styles);
				// Replace generic 'constant' when AST provides more accurate number/boolean styling.
				if (STYLE_BOOL_NULL.equals(sem.styleClass()) || STYLE_NUMBER.equals(sem.styleClass()))
					combined.remove("constant");
				combined.add(sem.styleClass());
				out.add(Collections.unmodifiableCollection(combined), ovEnd - ovStart);

				cursor = ovEnd;
				if (sem.end() <= spanEnd)
					semIdx++;
				else
					break;
			}

			if (cursor < spanEnd)
				out.add(styles, spanEnd - cursor);
			pos = spanEnd;
		}

		StyleSpans<Collection<String>> built = out.create();
		return built.length() == totalLen ? built : base;
	}

	private static boolean isPreserved(@Nonnull Collection<String> styles) {
		for (String s : styles) {
			if (PRESERVED_BASE_STYLES.contains(s))
				return true;
		}
		return false;
	}

	@Nullable
	private static String resolveMemberStyle(@Nullable ResolverAdapter resolver,
	                                           @Nonnull MemberSelectExpressionModel member,
	                                           int pos,
	                                           @Nonnull String name) {
		if (member.getParent() instanceof MethodInvocationExpressionModel inv && inv.getMethodSelect() == member)
			return STYLE_METHOD;
		if (resolver != null) {
			Resolution res = resolver.resolveAt(pos, member);
			if (res instanceof FieldResolution)
				return isConstantName(name) ? STYLE_CONST_FIELD : STYLE_FIELD;
			if (res instanceof MethodResolution)
				return STYLE_METHOD;
			if (res instanceof ClassResolution)
				return STYLE_TYPE;
		}
		if (isConstantName(name))
			return STYLE_CONST_FIELD;
		if (!name.isEmpty() && Character.isUpperCase(name.charAt(0)))
			return STYLE_TYPE;
		return STYLE_FIELD;
	}

	@Nullable
	private static String resolveNameStyle(@Nullable ResolverAdapter resolver, @Nonnull NameExpressionModel name) {
		if (name.getRange().isUnknown())
			return null;
		String text = name.getName();
		if (text.isEmpty())
			return null;
		if (resolver != null) {
			Resolution res = resolver.resolveAt(name.getRange().begin(), name);
			if (res instanceof FieldResolution)
				return isConstantName(text) ? STYLE_CONST_FIELD : STYLE_FIELD;
			if (res instanceof MethodResolution)
				return STYLE_METHOD;
			if (res instanceof ClassResolution)
				return STYLE_TYPE;
		}
		if (isConstantName(text))
			return STYLE_CONST_FIELD;
		return null;
	}

	private static boolean isConstantName(@Nonnull String name) {
		if (name.length() < 2)
			return false;
		boolean hasLetter = false;
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			if (Character.isUpperCase(c)) hasLetter = true;
			else if (c != '_' && !Character.isDigit(c)) return false;
		}
		return hasLetter;
	}

	@Nullable
	private static Range findMethodNameRange(@Nonnull String source, @Nonnull MethodModel method) {
		String name = method.getName();
		if (name.isEmpty() || "<init>".equals(name) || "<clinit>".equals(name))
			return null;
		Range r = method.getRange();
		if (r.isUnknown())
			return null;
		int searchStart = r.begin();
		Range ret = method.getReturnType().getRange();
		if (!ret.isUnknown() && ret.end() >= searchStart)
			searchStart = ret.end();
		int maxEnd = method.getMethodBody() != null ? method.getMethodBody().getRange().begin() : r.end();
		int paren = source.indexOf('(', searchStart);
		if (paren < 0 || paren > maxEnd)
			return null;
		int idx = source.lastIndexOf(name, paren - 1);
		if (idx < r.begin())
			return null;
		return new Range(idx, idx + name.length());
	}

	@Nullable
	private static Range extractSimpleIdentifierRange(@Nonnull String source, int start, int end) {
		// Skip generics or array brackets when locating the primary type identifier.
		int limit = end;
		int generic = source.indexOf('<', start);
		if (generic >= start && generic < limit)
			limit = generic;
		int bracket = source.indexOf('[', start);
		if (bracket >= start && bracket < limit)
			limit = bracket;
		return extractTrailingIdentifierRange(source, start, limit);
	}

	@Nullable
	private static Range extractTrailingIdentifierRange(@Nonnull String source, int start, int end) {
		int e = Math.min(end, source.length());
		while (e > start && Character.isWhitespace(source.charAt(e - 1))) e--;
		int s = e;
		while (s > start && Character.isJavaIdentifierPart(source.charAt(s - 1))) s--;
		if (s == e || !Character.isJavaIdentifierStart(source.charAt(s)))
			return null;
		return new Range(s, e);
	}

	private static void addRange(@Nonnull List<SemanticSpan> out, @Nonnull Range range, int textLen, @Nonnull String style) {
		if (!range.isUnknown())
			addRange(out, range.begin(), range.end(), textLen, style);
	}

	private static void addRange(@Nonnull List<SemanticSpan> out, int start, int end, int textLen, @Nonnull String style) {
		int s = Math.max(0, start);
		int e = Math.min(textLen, end);
		if (e > s)
			out.add(new SemanticSpan(s, e, style));
	}

	public record SemanticSpan(int start, int end, @Nonnull String styleClass) {
		public int length() {
			return end - start;
		}
	}
}
