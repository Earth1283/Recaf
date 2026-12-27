package software.coley.recaf.ui.control.richtext.source;

import org.junit.jupiter.api.Test;
import software.coley.recaf.services.source.AstService;
import software.coley.recaf.test.TestBase;
import software.coley.recaf.test.TestClassUtils;
import software.coley.recaf.workspace.model.Workspace;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
		AstService ast = recaf.get(AstService.class);
		var unit = ast.parseJava(ast.newJavaParser(), prefix + expression + "; }");
		var resolver = ast.newJavaResolver(workspace, workspace.findJvmClass("demo/ConstantFixture"), unit);
		int start = prefix.length() + expression.indexOf(selected);
		return JavaConstantExpressions.literalForSelection(unit, resolver, start, start + selected.length());
	}
}
