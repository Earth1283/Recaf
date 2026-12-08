package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import software.coley.recaf.RecafConstants;
import software.coley.recaf.info.ClassInfo;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.member.ClassMember;
import software.coley.recaf.info.member.LocalVariable;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.path.ClassMemberPathNode;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.PathNode;
import software.coley.recaf.services.source.AstResolveResult;
import software.coley.recaf.services.source.ResolverAdapter;
import software.coley.recaf.ui.control.richtext.inlay.InlayHint;
import software.coley.recaf.util.Types;
import software.coley.sourcesolver.model.CompilationUnitModel;
import software.coley.sourcesolver.model.LiteralExpressionModel;
import software.coley.sourcesolver.model.MethodInvocationExpressionModel;
import software.coley.sourcesolver.model.Model;
import software.coley.sourcesolver.model.NameExpressionModel;
import software.coley.sourcesolver.model.NewClassExpressionModel;
import software.coley.sourcesolver.model.TypeModel;
import software.coley.sourcesolver.model.VariableModel;
import software.coley.sourcesolver.resolve.result.DescribableResolution;
import software.coley.sourcesolver.resolve.result.MethodResolution;
import software.coley.sourcesolver.resolve.result.Resolution;
import software.coley.sourcesolver.util.Range;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Extracts {@link InlayHint} items from a parsed {@link CompilationUnitModel}.
 */
public final class JavaInlayHints {
	private static final Pattern SYNTHETIC_PARAM_NAME = Pattern.compile("^(this|var\\d+|arg\\d+|p\\d+|param\\d+)$");
	private static final int MAX_HINTS_PER_CLASS = 400;

	private JavaInlayHints() {}

	/**
	 * Collect inlay hints for the given compilation unit.
	 *
	 * @param unit
	 * 		Parsed AST compilation unit.
	 * @param resolver
	 * 		Optional resolver for cross-referencing workspace/classpath members.
	 *
	 * @return Collected inlay hints.
	 */
	@Nonnull
	public static List<InlayHint> collect(@Nonnull CompilationUnitModel unit, @Nullable ResolverAdapter resolver) {
		String source = unit.getInputSource();
		LineIndex lineIndex = LineIndex.of(source);
		List<InlayHint> hints = new ArrayList<>();

		unit.visit(model -> {
			if (hints.size() >= MAX_HINTS_PER_CLASS)
				return false;

			if (model instanceof MethodInvocationExpressionModel call) {
				collectMethodCallHints(unit, resolver, lineIndex, call, hints);
			} else if (model instanceof NewClassExpressionModel ctor) {
				collectConstructorCallHints(unit, resolver, lineIndex, ctor, hints);
			} else if (model instanceof LiteralExpressionModel literal) {
				collectLiteralHint(lineIndex, literal, hints);
			} else if (model instanceof VariableModel variable) {
				collectVarTypeHint(unit, resolver, lineIndex, variable, hints);
			}
			return true;
		});

		return hints;
	}

	private static void collectMethodCallHints(@Nonnull CompilationUnitModel unit,
	                                           @Nullable ResolverAdapter resolver,
	                                           @Nonnull LineIndex lineIndex,
	                                           @Nonnull MethodInvocationExpressionModel call,
	                                           @Nonnull List<InlayHint> hints) {
		if (resolver == null)
			return;
		Range range = call.getRange();
		if (range.isUnknown())
			return;

		int resolvePos = call.getMethodSelect().getRange().end() - 1;
		if (resolvePos < 0)
			resolvePos = range.begin();
		Resolution resolution = resolver.resolveAt(resolvePos, call);
		if (!(resolution instanceof MethodResolution methodResolution))
			return;

		AstResolveResult adapted = resolver.adapt(methodResolution, call);
		PathNode<?> path = adapted == null ? null : adapted.path();
		if (!(path instanceof ClassMemberPathNode memberPath) || !(memberPath.getValue() instanceof MethodMember method))
			return;

		int line = lineIndex.lineOf(range.end());
		int col = lineIndex.columnOf(range.end());

		// Synthetic access$NNN pass-through hint
		if (method.getName().startsWith("access$")) {
			ClassPathNode ownerPath = memberPath.getParent();
			if (ownerPath != null && ownerPath.getValue() instanceof JvmClassInfo jvmClass) {
				String target = resolveSyntheticAccessorTarget(jvmClass, method);
				if (target != null)
					hints.add(new InlayHint(line, col, InlayHint.Kind.SYNTHETIC, method.getName() + " \u2192 " + target));
			}
		}

		// Parameter name hints
		List<? extends Model> args = call.getArguments();
		if (!args.isEmpty()) {
			String paramHint = formatParameterNames(method, args);
			if (paramHint != null)
				hints.add(new InlayHint(line, col, InlayHint.Kind.PARAMETER, paramHint));
		}
	}

	private static void collectConstructorCallHints(@Nonnull CompilationUnitModel unit,
	                                                @Nullable ResolverAdapter resolver,
	                                                @Nonnull LineIndex lineIndex,
	                                                @Nonnull NewClassExpressionModel ctor,
	                                                @Nonnull List<InlayHint> hints) {
		if (resolver == null)
			return;
		List<? extends Model> args = ctor.getArguments();
		if (args.isEmpty())
			return;
		Range range = ctor.getRange();
		if (range.isUnknown())
			return;

		Resolution resolution = resolver.resolveAt(range.begin(), ctor);
		if (!(resolution instanceof MethodResolution methodResolution))
			return;

		AstResolveResult adapted = resolver.adapt(methodResolution, ctor);
		PathNode<?> path = adapted == null ? null : adapted.path();
		if (!(path instanceof ClassMemberPathNode memberPath) || !(memberPath.getValue() instanceof MethodMember method))
			return;

		String paramHint = formatParameterNames(method, args);
		if (paramHint != null) {
			int line = lineIndex.lineOf(range.end());
			int col = lineIndex.columnOf(range.end());
			hints.add(new InlayHint(line, col, InlayHint.Kind.PARAMETER, paramHint));
		}
	}

	@Nullable
	private static String formatParameterNames(@Nonnull MethodMember method, @Nonnull List<? extends Model> args) {
		Type[] argTypes = Type.getArgumentTypes(method.getDescriptor());
		if (argTypes.length == 0 || argTypes.length != args.size())
			return null;

		int slot = method.hasStaticModifier() ? 0 : 1;
		String[] names = new String[argTypes.length];
		boolean anyMeaningful = false;
		for (int i = 0; i < argTypes.length; i++) {
			String paramName = findLocalName(method, slot);
			slot += argTypes[i].getSize();
			if (paramName != null && !SYNTHETIC_PARAM_NAME.matcher(paramName).matches()) {
				// Skip redundant hint if argument is already an identifier with the same name
				if (args.get(i) instanceof NameExpressionModel ne && paramName.equals(ne.getName())) {
					names[i] = "_";
				} else {
					names[i] = paramName;
					anyMeaningful = true;
				}
			} else {
				names[i] = "_";
			}
		}
		if (!anyMeaningful)
			return null;
		return "(" + String.join(", ", names) + ")";
	}

	@Nullable
	private static String findLocalName(@Nonnull MethodMember method, int slot) {
		for (LocalVariable lv : method.getLocalVariables()) {
			if (lv.getIndex() == slot)
				return lv.getName();
		}
		return null;
	}

	private static void collectLiteralHint(@Nonnull LineIndex lineIndex,
	                                       @Nonnull LiteralExpressionModel literal,
	                                       @Nonnull List<InlayHint> hints) {
		LiteralExpressionModel.Kind kind = literal.getKind();
		if (kind != LiteralExpressionModel.Kind.INT && kind != LiteralExpressionModel.Kind.LONG)
			return;
		if (!(literal.getContent() instanceof Number num))
			return;
		Range range = literal.getRange();
		if (range.isUnknown())
			return;

		String decoded = decodeNumericLiteral(num, kind == LiteralExpressionModel.Kind.LONG);
		if (decoded != null) {
			int line = lineIndex.lineOf(range.end());
			int col = lineIndex.columnOf(range.end());
			hints.add(new InlayHint(line, col, InlayHint.Kind.LITERAL, "= " + decoded));
		}
	}

	@Nullable
	static String decodeNumericLiteral(@Nonnull Number num, boolean isLong) {
		if (!isLong) {
			int v = num.intValue();
			switch (v) {
				case 0xCAFEBABE:
					return "Java class";
				case 0x504B0304:
					return "\"PK\\u0003\\u0004\" (ZIP)";
				case 0x7F454C46:
					return "ELF";
				case 0x89504E47:
					return "PNG";
				case 0x4D5A9000:
					return "\"MZ..\" (PE)";
				case Integer.MIN_VALUE:
					return "Integer.MIN_VALUE";
				case Integer.MAX_VALUE:
					return "Integer.MAX_VALUE";
			}
			String ascii = decode4ByteAscii(v);
			if (ascii != null)
				return "\"" + ascii + "\"";
		} else {
			long v = num.longValue();
			if (v == Long.MIN_VALUE)
				return "Long.MIN_VALUE";
			if (v == Long.MAX_VALUE)
				return "Long.MAX_VALUE";
		}

		long ms = num.longValue();
		if (ms >= 10_000L && ms % 1000L == 0L) {
			if (ms % 86_400_000L == 0L)
				return (ms / 86_400_000L) + "d";
			if (ms % 3_600_000L == 0L)
				return (ms / 3_600_000L) + "h";
			if (ms % 60_000L == 0L)
				return (ms / 60_000L) + "m";
			if (ms <= 300_000L)
				return (ms / 1000L) + "s";
		}
		return null;
	}

	@Nullable
	private static String decode4ByteAscii(int v) {
		byte[] bytes = {
				(byte) ((v >>> 24) & 0xFF),
				(byte) ((v >>> 16) & 0xFF),
				(byte) ((v >>> 8) & 0xFF),
				(byte) (v & 0xFF)
		};
		for (byte b : bytes) {
			if (b < 0x20 || b > 0x7E)
				return null;
		}
		return new String(bytes, java.nio.charset.StandardCharsets.US_ASCII);
	}

	private static void collectVarTypeHint(@Nonnull CompilationUnitModel unit,
	                                       @Nullable ResolverAdapter resolver,
	                                       @Nonnull LineIndex lineIndex,
	                                       @Nonnull VariableModel variable,
	                                       @Nonnull List<InlayHint> hints) {
		if (resolver == null)
			return;
		Range range = variable.getRange();
		if (range.isUnknown())
			return;

		TypeModel type = variable.getType();
		boolean isVar = type != null && !type.getRange().isUnknown() && "var".equals(type.getSource(unit));
		if (!isVar && (type == null || type.getRange().isUnknown())) {
			String decl = variable.getSource(unit);
			isVar = decl.startsWith("var ") || decl.contains(" var ");
		}
		if (!isVar)
			return;

		Resolution res = variable.resolve(resolver);
		if (!(res instanceof DescribableResolution) && variable.getValue() != null)
			res = variable.getValue().resolve(resolver);
		if (res instanceof DescribableResolution descRes) {
			String pretty = Types.pretty(descRes.getDescribableEntry().getDescriptor());
			int dot = pretty.lastIndexOf('.');
			String simple = dot >= 0 ? pretty.substring(dot + 1) : pretty;
			int hintOffset = (type != null && !type.getRange().isUnknown()) ? type.getRange().end() : range.begin();
			int line = lineIndex.lineOf(hintOffset);
			int col = lineIndex.columnOf(hintOffset);
			hints.add(new InlayHint(line, col, InlayHint.Kind.TYPE, ": " + simple));
		}
	}

	@Nullable
	private static String resolveSyntheticAccessorTarget(@Nonnull JvmClassInfo owner, @Nonnull MethodMember method) {
		String[] target = {null};
		ClassReader reader = owner.getClassReader();
		reader.accept(new ClassVisitor(RecafConstants.getAsmVersion()) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
				if (!method.getName().equals(name) || !method.getDescriptor().equals(descriptor))
					return null;
				return new MethodVisitor(RecafConstants.getAsmVersion()) {
					@Override
					public void visitFieldInsn(int opcode, String ownerName, String fieldName, String fieldDesc) {
						if (target[0] == null)
							target[0] = fieldName;
					}

					@Override
					public void visitMethodInsn(int opcode, String ownerName, String methodName, String methodDesc, boolean isInterface) {
						if (target[0] == null)
							target[0] = methodName + "()";
					}
				};
			}
		}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return target[0];
	}

	/**
	 * Fast O(log N) offset-to-line/column lookup without requiring a JavaFX {@code CodeArea}.
	 */
	static final class LineIndex {
		private final int[] lineStarts;

		private LineIndex(int[] lineStarts) {
			this.lineStarts = lineStarts;
		}

		@Nonnull
		static LineIndex of(@Nonnull String source) {
			List<Integer> starts = new ArrayList<>();
			starts.add(0);
			for (int i = 0; i < source.length(); i++) {
				if (source.charAt(i) == '\n')
					starts.add(i + 1);
			}
			int[] arr = new int[starts.size()];
			for (int i = 0; i < starts.size(); i++)
				arr[i] = starts.get(i);
			return new LineIndex(arr);
		}

		int lineOf(int offset) {
			int idx = Arrays.binarySearch(lineStarts, Math.max(0, offset));
			if (idx >= 0)
				return idx + 1;
			return -idx - 1;
		}

		int columnOf(int offset) {
			int lineIdx = lineOf(offset) - 1;
			return Math.max(0, offset - lineStarts[lineIdx]);
		}
	}
}
