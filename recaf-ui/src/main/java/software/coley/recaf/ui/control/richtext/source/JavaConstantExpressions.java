package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nullable;
import software.coley.sourcesolver.model.ArrayAccessExpressionModel;
import software.coley.sourcesolver.model.AssignmentExpressionModel;
import software.coley.sourcesolver.model.BinaryExpressionModel;
import software.coley.sourcesolver.model.CastExpressionModel;
import software.coley.sourcesolver.model.CompilationUnitModel;
import software.coley.sourcesolver.model.ExpressionStatementModel;
import software.coley.sourcesolver.model.LiteralExpressionModel;
import software.coley.sourcesolver.model.MemberSelectExpressionModel;
import software.coley.sourcesolver.model.MethodInvocationExpressionModel;
import software.coley.sourcesolver.model.Model;
import software.coley.sourcesolver.model.NameExpressionModel;
import software.coley.sourcesolver.model.ParenthesizedExpressionModel;
import software.coley.sourcesolver.model.TypeModel;
import software.coley.sourcesolver.model.UnaryExpressionModel;
import software.coley.sourcesolver.model.VariableModel;
import software.coley.sourcesolver.resolve.Resolver;
import software.coley.sourcesolver.resolve.result.ClassResolution;
import software.coley.sourcesolver.resolve.result.PackageResolution;
import software.coley.sourcesolver.resolve.result.UnknownResolution;

/** Folds selected Java numeric expressions without executing code from the workspace. */
final class JavaConstantExpressions {
	private JavaConstantExpressions() {}

	@Nullable
	static Replacement replacementForSelection(CompilationUnitModel unit, @Nullable Resolver resolver, int start, int end) {
		String source = unit.getInputSource();
		if (start < 0 || end > source.length() || start >= end || end - start > 4096)
			return null;
		int expressionEnd = end;
		if (source.charAt(end - 1) == ';') {
			expressionEnd--;
			while (expressionEnd > start && Character.isWhitespace(source.charAt(expressionEnd - 1)))
				expressionEnd--;
		}
		for (Model model = unit.getDeepestNonErroneousChildAtPosition(start); model != null; model = model.getParent()) {
			var range = model.getRange();
			if (range.begin() != start)
				continue;
			Model expression = model;
			if (model instanceof VariableModel declaration) {
				expression = declaration.getValue();
				if (expression == null || expression.getRange().isUnknown() ||
						(range.end() != end && expression.getRange().end() != expressionEnd) ||
						declaration.getParent().getChildren().stream().anyMatch(sibling -> sibling != declaration &&
								sibling instanceof VariableModel && sibling.getRange().begin() == start))
					continue;
			} else if (range.end() != expressionEnd) {
				continue;
			} else if (model instanceof AssignmentExpressionModel assignment) {
				if (assignment.getOperator() != AssignmentExpressionModel.Operator.SET ||
						!(assignment.getVariable() instanceof NameExpressionModel ||
								assignment.getVariable() instanceof MemberSelectExpressionModel ||
								assignment.getVariable() instanceof ArrayAccessExpressionModel))
					return null;
				expression = assignment.getExpression();
			}
			if (expression instanceof LiteralExpressionModel)
				continue;
			if (expression.getParent() instanceof ExpressionStatementModel)
				return null;
			var expressionRange = expression.getRange();
			if (expressionRange.isUnknown() || expressionRange.begin() < start || expressionRange.end() > expressionEnd)
				return null;
			try {
				String literal = switch (evaluate(unit, resolver, expression, 128)) {
					case Long value -> value + "L";
					case Float value -> Float.isFinite(value) ? value + "F" : null;
					case Double value -> Double.isFinite(value) ? value.toString() : null;
					case Byte value -> "(byte) " + value;
					case Short value -> "(short) " + value;
					case Character value -> "(char) " + (int) value;
					case Integer value -> value.toString();
					case null, default -> null;
				};
				if (literal == null || literal.equals(expression.getSource(unit)))
					return null;
				return new Replacement(expressionRange.begin(), expressionRange.end(), literal);
			} catch (ArithmeticException ignored) {
				// Integer division or remainder by zero has no replacement.
				return null;
			}
		}
		return null;
	}

	record Replacement(int start, int end, String literal) {}

	@Nullable
	private static Object evaluate(CompilationUnitModel unit, @Nullable Resolver resolver, Model model, int depth) {
		if (depth == 0)
			return null;
		int nextDepth = depth - 1;
		return switch (model) {
			case LiteralExpressionModel literal -> switch (literal.getKind()) {
				case INT, LONG, FLOAT, DOUBLE, CHAR -> literal.getContent();
				default -> null;
			};
			case ParenthesizedExpressionModel group -> evaluate(unit, resolver, group.getExpression(), nextDepth);
			case UnaryExpressionModel unary -> unary(unary.getOperator(), number(evaluate(unit, resolver, unary.getExpression(), nextDepth)));
			case BinaryExpressionModel binary -> binary(binary.getOperator(),
					number(evaluate(unit, resolver, binary.getLeft(), nextDepth)),
					number(evaluate(unit, resolver, binary.getRight(), nextDepth)));
			case CastExpressionModel cast -> cast(unit, cast, number(evaluate(unit, resolver, cast.getExpression(), nextDepth)));
			case MethodInvocationExpressionModel call -> rotate(unit, resolver, call, nextDepth);
			case null, default -> null;
		};
	}

	@Nullable
	private static Number number(@Nullable Object value) {
		return switch (value) {
			case Number number -> number;
			case Character character -> (int) character;
			case null, default -> null;
		};
	}

	@Nullable
	private static Number unary(UnaryExpressionModel.Operator operator, @Nullable Number operand) {
		return switch (operator) {
			case POSITIVE -> switch (operand) {
				case Byte value -> value.intValue();
				case Short value -> value.intValue();
				case null, default -> operand;
			};
			case NEGATIVE -> switch (operand) {
				case Long value -> -value;
				case Float value -> -value;
				case Double value -> -value;
				case Number value -> -value.intValue();
				case null -> null;
			};
			case BIT_NOT -> switch (operand) {
				case Long value -> ~value;
				case null -> null;
				default -> integral(operand) ? ~operand.intValue() : null;
			};
			default -> null;
		};
	}

	@Nullable
	private static Number binary(BinaryExpressionModel.Operator operator, @Nullable Number left, @Nullable Number right) {
		if (left == null || right == null)
			return null;
		boolean shift = switch (operator) {
			case SHIFT_LEFT, SHIFT_RIGHT, SHIFT_RIGHT_UNSIGNED -> true;
			default -> false;
		};
		if (shift) {
			if (!integral(left) || !integral(right))
				return null;
			int distance = right.intValue();
			if (left instanceof Long value) {
				return switch (operator) {
					case SHIFT_LEFT -> value << distance;
					case SHIFT_RIGHT -> value >> distance;
					default -> value >>> distance;
				};
			}
			int value = left.intValue();
			return switch (operator) {
				case SHIFT_LEFT -> value << distance;
				case SHIFT_RIGHT -> value >> distance;
				default -> value >>> distance;
			};
		}
		if (left instanceof Double || right instanceof Double) {
			double a = left.doubleValue(), b = right.doubleValue();
			return switch (operator) {
				case PLUS -> a + b;
				case MINUS -> a - b;
				case MULTIPLY -> a * b;
				case DIVIDE -> a / b;
				case REMAINDER -> a % b;
				default -> null;
			};
		}
		if (left instanceof Float || right instanceof Float) {
			float a = left.floatValue(), b = right.floatValue();
			return switch (operator) {
				case PLUS -> a + b;
				case MINUS -> a - b;
				case MULTIPLY -> a * b;
				case DIVIDE -> a / b;
				case REMAINDER -> a % b;
				default -> null;
			};
		}
		long a = left.longValue(), b = right.longValue();
		Long result = switch (operator) {
			case PLUS -> a + b;
			case MINUS -> a - b;
			case MULTIPLY -> a * b;
			case DIVIDE -> a / b;
			case REMAINDER -> a % b;
			case BIT_AND -> a & b;
			case BIT_OR -> a | b;
			case BIT_XOR -> a ^ b;
			default -> null;
		};
		if (result == null || left instanceof Long || right instanceof Long)
			return result;
		return result.intValue();
	}

	private static boolean integral(Number value) {
		return !(value instanceof Float || value instanceof Double);
	}

	@Nullable
	private static Object cast(CompilationUnitModel unit, CastExpressionModel cast, @Nullable Number value) {
		if (value == null || !(cast.getType() instanceof TypeModel type) || type.getKind() != TypeModel.Kind.PRIMITIVE)
			return null;
		return switch (type.getSource(unit)) {
			case "byte" -> value.byteValue();
			case "short" -> value.shortValue();
			case "char" -> (char) value.intValue();
			case "int" -> value.intValue();
			case "long" -> value.longValue();
			case "float" -> value.floatValue();
			case "double" -> value.doubleValue();
			default -> null;
		};
	}

	@Nullable
	private static Number rotate(CompilationUnitModel unit, @Nullable Resolver resolver, MethodInvocationExpressionModel call, int depth) {
		String name = call.getMethodName();
		Model receiver = call.getReceiver();
		if (resolver == null || receiver == null || receiver.getRange().isUnknown() || call.getArguments().size() != 2 ||
				!("rotateLeft".equals(name) || "rotateRight".equals(name)))
			return null;
		String ownerName = rotationOwner(resolver, receiver);
		if (!"java/lang/Integer".equals(ownerName) && !"java/lang/Long".equals(ownerName))
			return null;
		Number value = number(evaluate(unit, resolver, call.getArguments().get(0), depth));
		Number distance = number(evaluate(unit, resolver, call.getArguments().get(1), depth));
		if (value == null || !integral(value) || distance == null || !integral(distance) || distance instanceof Long)
			return null;
		boolean left = "rotateLeft".equals(name);
		if ("java/lang/Long".equals(ownerName))
			return left ? Long.rotateLeft(value.longValue(), distance.intValue()) : Long.rotateRight(value.longValue(), distance.intValue());
		if (value instanceof Long)
			return null;
		return left ? Integer.rotateLeft(value.intValue(), distance.intValue()) : Integer.rotateRight(value.intValue(), distance.intValue());
	}

	@Nullable
	private static String rotationOwner(Resolver resolver, Model receiver) {
		if (receiver instanceof NameExpressionModel &&
				resolver.resolveAt(receiver.getRange().end() - 1, receiver) instanceof ClassResolution owner)
			return owner.getClassEntry().getName();
		// A package-qualified name can be unresolved as an expression. Ensure its root is a package, not a value.
		if (receiver instanceof MemberSelectExpressionModel type &&
				type.getContext() instanceof MemberSelectExpressionModel pkg && "lang".equals(pkg.getName()) &&
				pkg.getContext() instanceof NameExpressionModel root && "java".equals(root.getName())) {
			var resolution = resolver.resolveAt(root.getRange().begin(), root);
			if (resolution instanceof PackageResolution || resolution instanceof UnknownResolution)
				return "java/lang/" + type.getName();
		}
		return null;
	}
}
