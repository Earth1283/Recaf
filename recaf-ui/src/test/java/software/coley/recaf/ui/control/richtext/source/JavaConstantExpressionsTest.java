package software.coley.recaf.ui.control.richtext.source;

import org.junit.jupiter.api.Test;
import software.coley.recaf.services.source.AstService;
import software.coley.recaf.test.TestBase;
import software.coley.recaf.test.TestClassUtils;
import software.coley.recaf.workspace.model.Workspace;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class JavaConstantExpressionsTest extends TestBase {
	@Test
	void foldsNumericExpressionsWithJavaTypesAndPromotion() {
		var examples = List.of(
				Map.entry("(-155009962 ^ 690057111) + 73244475", String.valueOf((-155009962 ^ 690057111) + 73244475)),
				Map.entry("426.82758F * 382.90323F", (426.82758F * 382.90323F) + "F"),
				Map.entry("-6925190034101902630L ^ -7046029254386353132L", (-6925190034101902630L ^ -7046029254386353132L) + "L"),
				Map.entry("Long.rotateRight(6297855079602229953L, 43) ^ 4213771189856431311L",
						(Long.rotateRight(6297855079602229953L, 43) ^ 4213771189856431311L) + "L"),
				Map.entry("Integer.rotateRight(-1788665566, 16) ^ 555914595", String.valueOf(Integer.rotateRight(-1788665566, 16) ^ 555914595)),
				Map.entry("java.lang.Long.rotateLeft(1L, 65)", "2L"),
				Map.entry("(2147483647 + 1) / 2", "-1073741824"),
				Map.entry("-1 >>> 33L", "2147483647"),
				Map.entry("-1L >>> 33", "2147483647L"),
				Map.entry("(byte) (0xFF + 2)", "(byte) 1"),
				Map.entry("-0.0F * 1F", "-0.0F"),
				Map.entry("3.5 +\n 1F", "4.5"));
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(TestClassUtils.createClass("demo/ConstantFixture", null)));
		try {
			for (var example : examples)
				assertEquals(example.getValue(), fold(workspace, example.getKey(), example.getKey()), example.getKey());
		} finally {
			workspace.close();
		}
	}

	@Test
	void selectingADeclarationReplacesOnlyItsInitializer() {
		String expression = "(-155009962 ^ 690057111) + 73244475";
		String prefix = "package demo; class ConstantFixture { void run() { int other = " + expression + "; ";
		String suffix = " } }";
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(TestClassUtils.createClass("demo/ConstantFixture", null)));
		try {
			String declaration = "int var10000 = " + expression + ";";
			String expected = prefix + "int var10000 = -465472772;" + suffix;
			assertDeclarationEdit(workspace, prefix + declaration + suffix, prefix.length(), declaration.length(), expected);
			assertDeclarationEdit(workspace, prefix + declaration + suffix, prefix.length(), declaration.length() - 1, expected);

			String formatted = "final int var10000 =\n\t" + expression + " /* keep this */ ;";
			assertDeclarationEdit(workspace, prefix + formatted + suffix, prefix.length(), formatted.length(),
					prefix + "final int var10000 =\n\t-465472772 /* keep this */ ;" + suffix);

			String multiple = "int a = 1 + 2, b = 3 + 4;";
			assertNull(replacement(workspace, prefix + multiple + suffix, prefix.length(), prefix.length() + multiple.length()));
		} finally {
			workspace.close();
		}
	}

	@Test
	void foldsAssignmentSelectionsAndLeavesTrailingSemicolonsInPlace() {
		String prefix = "package demo; class ConstantFixture { void run() { int value = 0; ";
		String assignment = "value = -4 * 2  ;";
		String source = prefix + assignment + " } }";
		int end = prefix.length() + assignment.length();
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(TestClassUtils.createClass("demo/ConstantFixture", null)));
		try {
			int expressionStart = source.indexOf("-4");
			for (int start : new int[]{prefix.length(), expressionStart}) {
				var edit = replacement(workspace, source, start, end);
				assertNotNull(edit);
				assertEquals(new JavaConstantExpressions.Replacement(expressionStart, expressionStart + "-4 * 2".length(), "-8"), edit);
				assertEquals(prefix + "value = -8  ; } }", source.substring(0, edit.start()) + edit.literal() + source.substring(edit.end()));
			}
			for (String invalid : List.of("000 = -4<num>2;", "000 = -4 * 2;", "-4 * 2;"))
				assertNull(replacement(workspace, prefix + invalid + " } }", prefix.length(), prefix.length() + invalid.length()), invalid);
		} finally {
			workspace.close();
		}
	}

	@Test
	void refusesPartialSelectionsAndCallsWithUnverifiedReceivers() {
		// The same-package Integer takes precedence over java.lang.Integer.
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(
				TestClassUtils.createClass("demo/ConstantFixture", null), TestClassUtils.createClass("demo/Integer", null)));
		try {
			assertNull(fold(workspace, "1 + 2 * 3", "1 + 2"));
			assertNull(fold(workspace, "Integer.rotateRight(1, 1) ^ 2", "Integer.rotateRight(1, 1) ^ 2"));
			assertNull(fold(workspace, "new java.lang.Integer(1).rotateRight(1, 1)", "new java.lang.Integer(1).rotateRight(1, 1)"));
			assertNull(fold(workspace, "getValue() + 1", "getValue() + 1"));
			assertNull(fold(workspace, "4 / 0", "4 / 0"));
			assertNull(fold(workspace, "1.0F / 0.0F", "1.0F / 0.0F"));
		} finally {
			workspace.close();
		}
	}

	private static String fold(Workspace workspace, String expression, String selected) {
		String prefix = "package demo; class ConstantFixture { Object value = ";
		int start = prefix.length() + expression.indexOf(selected);
		var edit = replacement(workspace, prefix + expression + "; }", start, start + selected.length());
		return edit == null ? null : edit.literal();
	}

	private static void assertDeclarationEdit(Workspace workspace, String source, int start, int length, String expected) {
		var edit = replacement(workspace, source, start, start + length);
		assertNotNull(edit);
		assertEquals("-465472772", edit.literal());
		assertEquals(expected, source.substring(0, edit.start()) + edit.literal() + source.substring(edit.end()));
	}

	private static JavaConstantExpressions.Replacement replacement(Workspace workspace, String source, int start, int end) {
		AstService ast = recaf.get(AstService.class);
		var unit = ast.parseJava(ast.newJavaParser(), source);
		var resolver = ast.newJavaResolver(workspace, workspace.findJvmClass("demo/ConstantFixture"), unit);
		return JavaConstantExpressions.replacementForSelection(unit, resolver, start, end);
	}
}
