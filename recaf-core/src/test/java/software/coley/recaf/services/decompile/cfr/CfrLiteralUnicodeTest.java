package software.coley.recaf.services.decompile.cfr;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.tree.FieldNode;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.builder.JvmClassInfoBuilder;
import software.coley.recaf.services.decompile.DecompileResult;
import software.coley.recaf.services.workspace.BasicWorkspaceManager;
import software.coley.recaf.services.workspace.WorkspaceManagerConfig;
import software.coley.recaf.test.TestClassUtils;

import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.ACC_FINAL;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;

class CfrLiteralUnicodeTest {
	private static final String VISIBLE = "§ français 中文 🙂 e\u0301";
	private static final String ESCAPED = "\\u00e9; \\é; \"é\"; '\n\t";
	private static final String INVISIBLE = "\u0000\u007f\u009f\u00a0\u034f\u0378\u115f\u200b\u2028\u202e\u2800"
			+ "\ue000\ufe0f\ufeff\ud800X\udc00\udb40\udd00\udb80\udc00";
	private static final JvmClassInfo INPUT = TestClassUtils.createClass("demo/Literals", node -> {
		int constant = ACC_PUBLIC | ACC_STATIC | ACC_FINAL;
		node.fields.add(new FieldNode(constant, "VISIBLE", "Ljava/lang/String;", null, VISIBLE));
		node.fields.add(new FieldNode(constant, "ESCAPED", "Ljava/lang/String;", null, ESCAPED));
		node.fields.add(new FieldNode(constant, "INVISIBLE", "Ljava/lang/String;", null, INVISIBLE));
		node.fields.add(new FieldNode(constant, "CHARACTER", "C", null, (int) '中'));
		node.fields.add(new FieldNode(constant, "é", "I", null, 1));
	});

	@Test
	void defaultRevealsVisibleUnicodeWithoutChangingLiteralValues(@TempDir Path directory) throws Exception {
		String source = decompile(new CfrConfig());
		assertTrue(source.contains("\"" + VISIBLE + "\""), source);
		assertTrue(source.contains("\"\\\\u00e9; \\\\é; \\\"é\\\"; '\\n\\t\""), source);
		assertTrue(source.contains("'中'"), source);
		assertTrue(source.contains("int \\u00e9 = 1"), source);
		assertTrue(source.contains("\"\\u0000\\u007f\\u009f\\u00a0\\u034f\\u0378\\u115f\\u200b\\u2028\\u202e\\u2800"
				+ "\\ue000\\ufe0f\\ufeff\\ud800X\\udc00\\udb40\\udd00\\udb80\\udc00\""), source);

		Path file = Files.writeString(directory.resolve("Literals.java"), source);
		assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
				"-encoding", "UTF-8", "-d", directory.toString(), file.toString()), source);
		JvmClassInfo recompiled = new JvmClassInfoBuilder(Files.readAllBytes(directory.resolve("demo/Literals.class"))).build();
		assertEquals(VISIBLE, recompiled.getDeclaredField("VISIBLE", "Ljava/lang/String;").getDefaultValue());
		assertEquals(ESCAPED, recompiled.getDeclaredField("ESCAPED", "Ljava/lang/String;").getDefaultValue());
		assertEquals(INVISIBLE, recompiled.getDeclaredField("INVISIBLE", "Ljava/lang/String;").getDefaultValue());
		assertEquals((int) '中', recompiled.getDeclaredField("CHARACTER", "C").getDefaultValue());
	}

	@Test
	void explicitHideUtfOptionsKeepNativeCfrBehavior() {
		var config = new CfrConfig();
		config.getHideutf().setValue(CfrConfig.BooleanOption.TRUE);
		String escaped = decompile(config);
		assertTrue(escaped.contains("\\u00a7 fran\\u00e7ais \\u4e2d\\u6587 \\ud83d\\ude42 e\\u0301"), escaped);
		assertTrue(escaped.contains("'\\u4e2d'"), escaped);

		config.getHideutf().setValue(CfrConfig.BooleanOption.FALSE);
		String raw = decompile(config);
		assertTrue(raw.contains("\"" + VISIBLE + "\""), raw);
		assertTrue(raw.contains("'\\u4e2d'"), raw);
	}

	@Test
	void onlyClosedLiteralsHaveTheirUnicodeEscapesRevealed() {
		String source = """
				// "\\u00e9"
				/* '\\u00e9' */
				String \\u00e9 = "\\u00e9";
				String block = \"""
					/* \\u00e9 */
					\""";
				String unfinished = "\\u00e9
				""";
		String expected = """
				// "\\u00e9"
				/* '\\u00e9' */
				String \\u00e9 = "é";
				String block = \"""
					/* é */
					\""";
				String unfinished = "\\u00e9
				""";
		assertEquals(expected, CfrLiteralUnicode.reveal(source));
	}

	private static String decompile(CfrConfig config) {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(INPUT));
		var manager = new BasicWorkspaceManager(new WorkspaceManagerConfig());
		var result = new CfrDecompiler(manager, config).decompile(workspace, INPUT);
		assertEquals(DecompileResult.ResultType.SUCCESS, result.getType());
		return result.getText();
	}
}
