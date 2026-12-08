package software.coley.recaf.ui.control.richtext.source;

import org.junit.jupiter.api.Test;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.services.comment.ClassComments;
import software.coley.recaf.services.comment.CommentManager;
import software.coley.recaf.services.comment.WorkspaceComments;
import software.coley.recaf.services.navigation.Actions;
import software.coley.recaf.services.search.SearchService;
import software.coley.recaf.services.source.AstService;
import software.coley.recaf.services.source.ResolverAdapter;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.test.TestBase;
import software.coley.recaf.test.TestClassUtils;
import software.coley.recaf.test.dummy.ClassWithInner;
import software.coley.recaf.ui.control.richtext.codelens.CodeLensItem;
import software.coley.recaf.ui.control.richtext.inlay.InlayHint;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.sourcesolver.model.CompilationUnitModel;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link JavaInlayHints} and {@link JavaCodeLens}.
 */
class JavaInlayHintsAndCodeLensTest extends TestBase {
	@Test
	void collectsLiteralAndVarInlayHints() throws IOException {
		String source = """
				package software.coley.recaf.test.dummy;
				public class ClassWithInner {
					void demo() {
						int magic = 0xCAFEBABE;
						int ascii = 0x41424344;
						long timeout = 3600000L;
						var text = "hello";
					}
				}
				""";
		JvmClassInfo outerInfo = TestClassUtils.fromRuntimeClass(ClassWithInner.class);
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(outerInfo));
		ClassPathNode classPath = workspace.findClass(outerInfo.getName());
		assertNotNull(classPath);

		AstService astService = recaf.get(AstService.class);
		CompilationUnitModel unit;
		synchronized (astService.getSharedJavaParser()) {
			unit = astService.getSharedJavaParser().parse(source);
		}
		ResolverAdapter resolver = astService.newJavaResolver(workspace, classPath, unit);

		List<InlayHint> hints = JavaInlayHints.collect(unit, resolver);
		assertTrue(hints.stream().anyMatch(h -> h.kind() == InlayHint.Kind.LITERAL && h.text().contains("Java class")),
				"Expected Java class magic hint for 0xCAFEBABE, got: " + hints);
		assertTrue(hints.stream().anyMatch(h -> h.kind() == InlayHint.Kind.LITERAL && h.text().contains("\"ABCD\"")),
				"Expected ASCII hint for 0x41424344, got: " + hints);
		assertTrue(hints.stream().anyMatch(h -> h.kind() == InlayHint.Kind.LITERAL && h.text().contains("1h")),
				"Expected 1h duration hint for 3600000L, got: " + hints);
		assertTrue(hints.stream().anyMatch(h -> h.kind() == InlayHint.Kind.TYPE && h.text().contains("String")),
				"Expected String type hint for var, got: " + hints);
	}

	@Test
	void collectsCodeLensCommentsAndReferences() throws IOException {
		JvmClassInfo outerInfo = TestClassUtils.fromRuntimeClass(ClassWithInner.class);
		JvmClassInfo innerInfo = TestClassUtils.fromRuntimeClass(ClassWithInner.TheInner.class);
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(outerInfo, innerInfo));
		recaf.get(WorkspaceManager.class).setCurrent(workspace);

		ClassPathNode classPath = workspace.findClass(outerInfo.getName());
		assertNotNull(classPath);

		CommentManager commentManager = recaf.get(CommentManager.class);
		WorkspaceComments workspaceComments = commentManager.getOrCreateWorkspaceComments(workspace);
		ClassComments classComments = workspaceComments.getOrCreateClassComments(classPath);
		classComments.setClassComment("Entry point outer class\nSecond line");

		AstService astService = recaf.get(AstService.class);
		String source = """
				package software.coley.recaf.test.dummy;
				public class ClassWithInner {
					public static class TheInner {
					}
				}
				""";
		CompilationUnitModel unit;
		synchronized (astService.getSharedJavaParser()) {
			unit = astService.getSharedJavaParser().parse(source);
		}
		ResolverAdapter resolver = astService.newJavaResolver(workspace, classPath, unit);

		List<CodeLensItem> items = JavaCodeLens.collect(
				unit,
				resolver,
				workspace,
				commentManager,
				recaf.get(SearchService.class),
				null,
				true,
				true,
				() -> false
		);

		assertTrue(items.stream().anyMatch(i -> i.kind() == CodeLensItem.Kind.REFERENCE && i.text().contains("reference")),
				"Expected reference CodeLens header, got: " + items);
		assertTrue(items.stream().anyMatch(i -> i.kind() == CodeLensItem.Kind.COMMENT && i.text().equals("// Entry point outer class")),
				"Expected comment CodeLens header, got: " + items);
	}
}
