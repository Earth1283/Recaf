package software.coley.recaf.services.analysis.plugin;

import jakarta.annotation.Nonnull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.MethodNode;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.analysis.entry.EntryAnalysisService;
import software.coley.recaf.services.analysis.entry.EntryPoint;
import software.coley.recaf.services.analysis.entry.EntryPointKind;
import software.coley.recaf.services.analysis.plugin.semantic.CodeLocation;
import software.coley.recaf.services.analysis.plugin.semantic.PluginElement;
import software.coley.recaf.services.analysis.plugin.semantic.PluginElementKind;
import software.coley.recaf.services.analysis.plugin.semantic.PluginSemanticService;
import software.coley.recaf.services.workspace.io.ResourceImporter;
import software.coley.recaf.test.TestBase;
import software.coley.recaf.workspace.model.BasicWorkspace;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceFileResource;
import software.coley.recaf.workspace.model.resource.WorkspaceResourceBuilder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static software.coley.recaf.test.TestClassUtils.createClass;
import static software.coley.recaf.test.TestClassUtils.createFile;
import static software.coley.recaf.test.TestClassUtils.fromBundles;
import static software.coley.recaf.test.TestClassUtils.fromClasses;
import static software.coley.recaf.test.TestClassUtils.fromFiles;

/**
 * Tests for plugin entry point discovery that uses the plugin manifest as a signal.
 */
class MinecraftPluginEntryPointTest extends TestBase {
	private static EntryAnalysisService service;
	private static PluginSemanticService semanticService;

	@BeforeAll
	static void setupService() {
		service = recaf.get(EntryAnalysisService.class);
		semanticService = recaf.get(PluginSemanticService.class);
	}

	@Test
	void bukkitFindsOnDisable() {
		JvmClassInfo plugin = createClass("test/Plugin", node -> {
			node.superName = "org/bukkit/plugin/java/JavaPlugin";
			addEmptyMethod(node.methods, "onEnable", "()V");
			addEmptyMethod(node.methods, "onDisable", "()V");
		});
		List<EntryPoint> results = discover(fromClasses(plugin), null, null);

		assertEquals(Set.of("onEnable", "onDisable"), methodNames(results, EntryPointKind.MC_BUKKIT_PLUGIN_INIT));
	}

	@Test
	void bukkitUsesManifestMainWhenSuperclassIsUnrelated() {
		// Not a JavaPlugin as far as the class hierarchy is concerned, but plugin.yml says it is the main class.
		JvmClassInfo plugin = createClass("test/Weird", node -> addEmptyMethod(node.methods, "onEnable", "()V"));
		JvmClassInfo other = createClass("test/Other", node -> addEmptyMethod(node.methods, "onEnable", "()V"));
		List<EntryPoint> results = discover(fromClasses(plugin, other), "plugin.yml", "main: test.Weird\n");

		List<EntryPoint> bukkit = results.stream().filter(e -> e.kind() == EntryPointKind.MC_BUKKIT_PLUGIN_INIT).toList();
		assertEquals(1, bukkit.size(), "Only the class named by the manifest should be found");
		assertEquals("test/Weird", bukkit.getFirst().classPath().getValue().getName());
		assertEquals("onEnable", bukkit.getFirst().memberPath().getValue().getName());
	}

	@Test
	void bukkitManifestMainWithoutLifecycleMethodsPointsToClass() {
		JvmClassInfo plugin = createClass("test/Bare", node -> node.superName = "java/lang/Object");
		List<EntryPoint> results = discover(fromClasses(plugin), "plugin.yml", "main: test.Bare\n");

		assertEquals(1, results.size());
		EntryPoint entry = results.getFirst();
		assertEquals(EntryPointKind.MC_BUKKIT_PLUGIN_INIT, entry.kind());
		assertEquals("test/Bare", entry.classPath().getValue().getName());
		assertNull(entry.memberPath());
	}

	@Test
	void bukkitDoesNotDoubleReportWhenBothSignalsAgree() {
		JvmClassInfo plugin = createClass("test/Both", node -> {
			node.superName = "org/bukkit/plugin/java/JavaPlugin";
			addEmptyMethod(node.methods, "onEnable", "()V");
		});
		List<EntryPoint> results = discover(fromClasses(plugin), "plugin.yml", "main: test.Both\n");

		assertEquals(1, results.size());
	}

	@Test
	void paperManifestMainIsUsedToo() {
		JvmClassInfo plugin = createClass("test/PaperMain", node -> addEmptyMethod(node.methods, "onEnable", "()V"));
		List<EntryPoint> results = discover(fromClasses(plugin), "paper-plugin.yml", "main: test.PaperMain\n");

		assertEquals(Set.of("onEnable"), methodNames(results, EntryPointKind.MC_BUKKIT_PLUGIN_INIT));
	}

	@Test
	void bungeeFindsLifecycleMethods() {
		JvmClassInfo plugin = createClass("test/Proxy", node -> {
			node.superName = "net/md_5/bungee/api/plugin/Plugin";
			addEmptyMethod(node.methods, "onLoad", "()V");
			addEmptyMethod(node.methods, "onEnable", "()V");
			addEmptyMethod(node.methods, "onDisable", "()V");
		});
		List<EntryPoint> results = discover(fromClasses(plugin), null, null);

		assertEquals(Set.of("onLoad", "onEnable", "onDisable"), methodNames(results, EntryPointKind.MC_BUNGEE_PLUGIN_INIT));
		assertTrue(methodNames(results, EntryPointKind.MC_BUKKIT_PLUGIN_INIT).isEmpty());
	}

	@Test
	void bungeeUsesManifestMain() {
		JvmClassInfo plugin = createClass("test/Proxy", node -> addEmptyMethod(node.methods, "onEnable", "()V"));
		List<EntryPoint> results = discover(fromClasses(plugin), "bungee.yml", "main: test.Proxy\n");

		assertEquals(Set.of("onEnable"), methodNames(results, EntryPointKind.MC_BUNGEE_PLUGIN_INIT));
		assertTrue(methodNames(results, EntryPointKind.MC_BUKKIT_PLUGIN_INIT).isEmpty(),
				"A bungee.yml main class is not a Bukkit plugin");
	}

	@ParameterizedTest
	@CsvSource({
			"plugin.yml, org/bukkit/plugin/java/JavaPlugin",
			"paper-plugin.yml, org/bukkit/plugin/java/JavaPlugin",
			"bungee.yml, net/md_5/bungee/api/plugin/Plugin"
	})
	void lifecycleUsesNearestPublicInstanceMethodWithExactDescriptor(String manifestName, String apiClass) {
		JvmClassInfo main = createClass("test/Main", node -> {
			node.superName = "test/Loader";
			addEmptyMethod(node.methods, "onEnable", "(I)V");
			addEmptyMethod(node.methods, Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "onLoad", "()V");
			addEmptyMethod(node.methods, Opcodes.ACC_PRIVATE, "onDisable", "()V");
		});
		JvmClassInfo loader = createClass("test/Loader", node -> {
			node.superName = "test/Base";
			addEmptyMethod(node.methods, "onEnable", "()V");
		});
		JvmClassInfo base = createClass("test/Base", node -> {
			node.superName = apiClass;
			addEmptyMethod(node.methods, "onEnable", "()V");
			addEmptyMethod(node.methods, "onDisable", "()V");
		});
		JvmClassInfo api = createClass(apiClass, node -> addEmptyMethod(node.methods, "onLoad", "()V"));
		Workspace workspace = fromBundles(fromClasses(main, loader, base, api),
				fromFiles(createFile(manifestName, "main: test.Main\n".getBytes(StandardCharsets.UTF_8))));
		try {
			List<EntryPoint> entries = service.findEntryPoints(workspace, workspace.getPrimaryResource());
			assertEquals(3, entries.size());
			assertEquals(Set.of("test/Main", "test/Loader.onEnable()V", "test/Base.onDisable()V"),
					entries.stream().map(MinecraftPluginEntryPointTest::location).collect(Collectors.toSet()));

			var index = semanticService.buildIndex(workspace);
			assertEquals(List.of(CodeLocation.ofClass("test/Main")),
					index.ofKind(PluginElementKind.MAIN_CLASS).stream().map(PluginElement::location).toList());
			List<PluginElement> lifecycle = index.ofKind(PluginElementKind.LIFECYCLE);
			assertEquals(2, lifecycle.size());
			assertEquals(Set.of(CodeLocation.ofMember("test/Loader", "onEnable", "()V"),
							CodeLocation.ofMember("test/Base", "onDisable", "()V")),
					lifecycle.stream().map(PluginElement::location).collect(Collectors.toSet()));
			assertTrue(lifecycle.stream().allMatch(e -> CodeLocation.ofClass("test/Main").equals(e.related())));
		} finally {
			workspace.close();
		}
	}

	@Test
	void embeddedPluginResolvesLifecycleInItsOwnResource() {
		JvmClassInfo main = createClass("test/Main", node -> node.superName = "test/Loader");
		JvmClassInfo embeddedLoader = createClass("test/Loader",
				node -> addEmptyMethod(node.methods, "onEnable", "()V"));
		JvmClassInfo unrelatedLoader = createClass("test/Loader",
				node -> addEmptyMethod(node.methods, "onDisable", "()V"));
		WorkspaceFileResource embedded = new WorkspaceResourceBuilder()
				.withJvmClassBundle(fromClasses(main, embeddedLoader))
				.withFileBundle(fromFiles(createFile("plugin.yml", "main: test.Main\n".getBytes(StandardCharsets.UTF_8))))
				.withFileInfo(createFile("embedded.jar", new byte[0]))
				.build();
		var resource = new WorkspaceResourceBuilder()
				.withJvmClassBundle(fromClasses(unrelatedLoader))
				.withEmbeddedResources(Map.of("embedded.jar", embedded))
				.build();
		Workspace workspace = new BasicWorkspace(resource);
		try {
			List<EntryPoint> entries = service.findEntryPoints(workspace, resource);
			assertEquals(2, entries.size());
			assertEquals(Set.of("test/Main", "test/Loader.onEnable()V"),
					entries.stream().map(MinecraftPluginEntryPointTest::location).collect(Collectors.toSet()));
			EntryPoint lifecycle = entries.stream().filter(e -> e.memberPath() != null).findFirst().orElseThrow();
			assertSame(embeddedLoader, lifecycle.classPath().getValue());
		} finally {
			workspace.close();
		}
	}

	@ParameterizedTest
	@CsvSource({"nLogin, login", "nAntiBot, antibot"})
	void realLoaderWrapperLinksToInheritedLifecycle(String plugin, String packageName) throws IOException {
		String classPrefix = "com/nickuc/" + packageName + "/loader/";
		String wrapper = classPrefix + plugin + "BukkitLoader";
		String loader = classPrefix + "platform/BukkitLoader";
		Path fixture = Path.of("real-jars", plugin + ".jar");
		if (!Files.isRegularFile(fixture))
			fixture = Path.of("..").resolve(fixture);
		assumeTrue(Files.isRegularFile(fixture), "Missing fixture " + fixture);
		var resource = recaf.get(ResourceImporter.class).importResource(fixture);
		Workspace workspace = new BasicWorkspace(resource);
		try {
			var index = semanticService.buildIndex(workspace);
			assertTrue(index.ofKind(PluginElementKind.MAIN_CLASS).stream()
					.anyMatch(e -> e.location().equals(CodeLocation.ofClass(wrapper))));
			for (String method : List.of("onLoad", "onEnable", "onDisable")) {
				CodeLocation target = CodeLocation.ofMember(loader, method, "()V");
				List<PluginElement> matches = index.ofKind(PluginElementKind.LIFECYCLE).stream()
						.filter(e -> e.location().equals(target)).toList();
				assertEquals(1, matches.size(), target.toString());
				assertEquals(CodeLocation.ofClass(wrapper), matches.getFirst().related());
			}

			var entries = service.findEntryPoints(workspace, resource).stream()
					.filter(e -> e.kind() == EntryPointKind.MC_BUKKIT_PLUGIN_INIT).toList();
			assertEquals(1, entries.stream().map(MinecraftPluginEntryPointTest::location).filter(wrapper::equals).count());
			List<EntryPoint> callbacks = entries.stream().filter(e -> e.classPath().getValue().getName().equals(loader)).toList();
			assertEquals(3, callbacks.size());
			assertEquals(Set.of("onLoad", "onEnable", "onDisable"), methodNames(callbacks, EntryPointKind.MC_BUKKIT_PLUGIN_INIT));
		} finally {
			workspace.close();
		}
	}

	@Test
	void velocityUsesTheDescriptorWithoutAnAnnotationOrLifecycleMethod() {
		JvmClassInfo plugin = createClass("test/Velocity", node -> addEmptyMethod(node.methods, "onEnable", "()V"));
		List<EntryPoint> results = discover(fromClasses(plugin), "velocity-plugin.json",
				"""
				{"id":"example","main":"test.Velocity"}
				""");

		assertEquals(1, results.size());
		EntryPoint entry = results.getFirst();
		assertEquals(EntryPointKind.MC_VELOCITY_PLUGIN_INIT, entry.kind());
		assertEquals("test/Velocity", entry.classPath().getValue().getName());
		assertNull(entry.memberPath());
	}

	@Test
	void paperBootstrapperAndLoaderFoundByInterface() {
		JvmClassInfo bootstrap = createClass("test/Boot", node -> {
			node.interfaces.add("io/papermc/paper/plugin/bootstrap/PluginBootstrap");
			addEmptyMethod(node.methods, "bootstrap", "(Lio/papermc/paper/plugin/bootstrap/BootstrapContext;)V");
		});
		JvmClassInfo loader = createClass("test/Load", node -> {
			node.interfaces.add("io/papermc/paper/plugin/loader/PluginLoader");
			addEmptyMethod(node.methods, "classloader", "(Lio/papermc/paper/plugin/loader/PluginClasspathBuilder;)V");
		});
		List<EntryPoint> results = discover(fromClasses(bootstrap, loader), null, null);

		assertEquals(Set.of("bootstrap", "classloader"), methodNames(results, EntryPointKind.MC_PAPER_PLUGIN_BOOTSTRAP));
	}

	@Test
	void paperBootstrapperFoundByManifestOnly() {
		// Does not declare the interface, so only the manifest ties it to being a bootstrapper.
		JvmClassInfo bootstrap = createClass("test/Boot", node ->
				addEmptyMethod(node.methods, "bootstrap", "(Lio/papermc/paper/plugin/bootstrap/BootstrapContext;)V"));
		JvmClassInfo unrelated = createClass("test/Unrelated", node ->
				addEmptyMethod(node.methods, "bootstrap", "(Lio/papermc/paper/plugin/bootstrap/BootstrapContext;)V"));
		List<EntryPoint> results = discover(fromClasses(bootstrap, unrelated), "paper-plugin.yml",
				"main: test.Main\nbootstrapper: test.Boot\n");

		List<EntryPoint> paper = results.stream().filter(e -> e.kind() == EntryPointKind.MC_PAPER_PLUGIN_BOOTSTRAP).toList();
		assertEquals(1, paper.size());
		assertEquals("test/Boot", paper.getFirst().classPath().getValue().getName());
	}

	private static List<EntryPoint> discover(@Nonnull JvmClassBundle classes,
	                                         String manifestName, String manifestText) {
		Workspace workspace = manifestName == null ?
				fromBundles(classes, fromFiles()) :
				fromBundles(classes, fromFiles(createFile(manifestName, manifestText.getBytes(StandardCharsets.UTF_8))));
		return service.findEntryPoints(workspace, workspace.getPrimaryResource());
	}

	private static String location(@Nonnull EntryPoint entry) {
		String owner = entry.classPath().getValue().getName();
		var memberPath = entry.memberPath();
		return memberPath == null ? owner : owner + '.' + memberPath.getValue().getName() + memberPath.getValue().getDescriptor();
	}

	private static Set<String> methodNames(@Nonnull List<EntryPoint> entries, @Nonnull EntryPointKind kind) {
		return entries.stream()
				.filter(e -> e.kind() == kind)
				.filter(e -> e.memberPath() != null)
				.map(e -> e.memberPath().getValue().getName())
				.collect(Collectors.toSet());
	}

	private static void addEmptyMethod(@Nonnull List<MethodNode> methods, @Nonnull String name, @Nonnull String desc) {
		addEmptyMethod(methods, Opcodes.ACC_PUBLIC, name, desc);
	}

	private static void addEmptyMethod(@Nonnull List<MethodNode> methods, int access, @Nonnull String name, @Nonnull String desc) {
		MethodNode method = new MethodNode(access, name, desc, null, null);
		method.visitCode();
		method.visitInsn(Opcodes.RETURN);
		method.visitEnd();
		methods.add(method);
	}
}
