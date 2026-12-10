package software.coley.recaf.services.analysis.plugin.semantic;

import jakarta.annotation.Nonnull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.analysis.plugin.MinecraftPluginAnalysisService;
import software.coley.recaf.services.analysis.plugin.view.PluginViewConfig;
import software.coley.recaf.services.analysis.plugin.view.PluginViewService;
import software.coley.recaf.services.analysis.plugin.view.PluginViewService.DeobfuscationStatus;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.inheritance.InheritanceGraphService;
import software.coley.recaf.services.workspace.io.ResourceImporter;
import software.coley.recaf.test.TestBase;
import software.coley.recaf.workspace.model.BasicWorkspace;
import software.coley.recaf.workspace.model.Workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Evaluation of {@link PluginSemanticService} and {@link PluginViewService} on {@code real-jars/} plugins.
 */
class RealJarsPluginRecoveryTest extends TestBase {
	private static final List<String> TARGET_JARS = List.of(
			"ShulkerPlus-O.jar",
			"AuthVH-2.0.0.jar",
			"KazeDL-1.0.0.jar",
			"AntiAttackRL-428.jar",
			"CommandBlocker-1.4.1.jar",
			"AltarSMP v2.8.1.jar",
			"UltimateAutoRestart-2026.05.jar",
			"LPC-Pro-2.0.4.jar",
			"LiteBans.jar",
			"hackedserver-3.6.0.jar",
			"Vulcan-2.9.7.12.jar",
			"UltraProtect.jar",
			"nAntiBot.jar",
			"nLogin.jar"
	);
	private static final Set<String> DEOBF_VIEW_JARS = Set.of(
			"ShulkerPlus-O.jar",
			"AuthVH-2.0.0.jar",
			"AltarSMP v2.8.1.jar",
			"UltimateAutoRestart-2026.05.jar",
			"LiteBans.jar",
			"hackedserver-3.6.0.jar",
			"Vulcan-2.9.7.12.jar"
	);

	static ResourceImporter importer;
	static PluginSemanticService semanticService;
	static PluginViewService viewService;
	static MinecraftPluginAnalysisService pluginAnalysisService;
	static InheritanceGraphService graphService;

	@BeforeAll
	static void setup() {
		importer = recaf.get(ResourceImporter.class);
		semanticService = recaf.get(PluginSemanticService.class);
		viewService = recaf.get(PluginViewService.class);
		pluginAnalysisService = recaf.get(MinecraftPluginAnalysisService.class);
		graphService = recaf.get(InheritanceGraphService.class);
	}

	@AfterEach
	void restoreDefaults() {
		semanticService.getServiceConfig().getUseColdSpotResolution().setValue(true);
		PluginViewConfig viewConfig = viewService.getServiceConfig();
		viewConfig.getDeobfuscatedView().setValue(false);
		workspaceManager.setCurrentIgnoringConditions(null);
	}

	@Test
	void evaluateRealJars() throws Exception {
		Path realJars = resolveRealJarsDir();
		assumeTrue(Files.isDirectory(realJars), "real-jars/ directory not present");

		for (String jarName : TARGET_JARS) {
			Path jarPath = realJars.resolve(jarName);
			if (!Files.isRegularFile(jarPath))
				continue;

			var resource = importer.importResource(jarPath);
			Workspace workspace = new BasicWorkspace(resource);
			try {
				int totalClasses = resource.getJvmClassBundle().size();
				long obfClasses = resource.getJvmClassBundle().values().stream()
						.map(JvmClassInfo::getName)
						.filter(name -> NameHeuristics.looksObfuscated(NameHeuristics.simpleName(name)))
						.count();
				var manifests = pluginAnalysisService.findManifests(workspace, resource);
				String platform = manifests.isEmpty() ? "none" : manifests.getFirst().manifest().platform().name();
				InheritanceGraph graph = graphService.getOrCreateInheritanceGraph(workspace);

				// 1. Baseline (useColdSpotResolution = false)
				semanticService.getServiceConfig().getUseColdSpotResolution().setValue(false);
				long t0 = System.currentTimeMillis();
				PluginIndex baseIndex = semanticService.buildIndex(workspace);
				List<NameSuggestion> baseSugs = SemanticNameSuggester.suggest(workspace, baseIndex, graph, true);
				long baseMs = System.currentTimeMillis() - t0;

				// 2. ColdSpot Indexing (useColdSpotResolution = true)
				semanticService.getServiceConfig().getUseColdSpotResolution().setValue(true);
				long t1 = System.currentTimeMillis();
				PluginIndex coldIndex = semanticService.buildIndex(workspace);
				List<NameSuggestion> coldSugs = SemanticNameSuggester.suggest(workspace, coldIndex, graph, true);
				long coldMs = System.currentTimeMillis() - t1;

				// Verify createMappings doesn't throw on recommended suggestions
				List<NameSuggestion> recommended = coldSugs.stream().filter(NameSuggestion::isRecommended).toList();
				var plan = semanticService.createMappings(workspace, recommended);
				assertNotNull(plan);

				// 3. Optional DeobfuscatedView + ColdSpot
				String deobfSummary = "skipped";
				if (DEOBF_VIEW_JARS.contains(jarName) && !manifests.isEmpty()) {
					workspaceManager.setCurrentIgnoringConditions(workspace);
					semanticService.getIndex(workspace);
					long t2 = System.currentTimeMillis();
					viewService.getServiceConfig().getDeobfuscatedView().setValue(true);
					viewService.requestDeobfuscatedView(workspace);
					DeobfuscationStatus status = awaitView(workspace, 30_000);
					long viewMs = System.currentTimeMillis() - t2;
					if (status.phase() == DeobfuscationStatus.Phase.READY) {
						Thread.sleep(600); // allow debounced setClassOverlay rebuild to run
						PluginIndex viewIndex = semanticService.getIndex(workspace);
						List<NameSuggestion> viewSugs = semanticService.suggestNames(workspace);
						long viewObf = viewSugs.stream().filter(NameSuggestion::currentLooksObfuscated).count();
						deobfSummary = String.format("READY(%d changed, %dms) -> elems=%d, sugs=%d (obf=%d)",
								status.changedClasses(), viewMs, viewIndex.elements().size(), viewSugs.size(), viewObf);
					} else {
						deobfSummary = status.phase() + " (" + viewMs + "ms)";
					}
					viewService.getServiceConfig().getDeobfuscatedView().setValue(false);
					workspaceManager.setCurrentIgnoringConditions(null);
				}

				long baseObf = baseSugs.stream().filter(NameSuggestion::currentLooksObfuscated).count();
				long coldObf = coldSugs.stream().filter(NameSuggestion::currentLooksObfuscated).count();
				Map<NamingClue, Long> byClue = coldSugs.stream()
						.collect(Collectors.groupingBy(NameSuggestion::clue, () -> new EnumMap<>(NamingClue.class), Collectors.counting()));

				System.out.printf("=== %s ===%n", jarName);
				System.out.printf("  Classes: %d (obf=%d) | Platform: %s | Mappings: %d ok, %d problems%n",
						totalClasses, obfClasses, platform, plan.count(), plan.problems().size());
				System.out.printf("  Baseline : elems=%d, sugs=%d (obf=%d) in %dms%n",
						baseIndex.elements().size(), baseSugs.size(), baseObf, baseMs);
				System.out.printf("  ColdSpot : elems=%d, sugs=%d (obf=%d) in %dms | Clues: %s%n",
						coldIndex.elements().size(), coldSugs.size(), coldObf, coldMs, byClue);
				System.out.printf("  DeobfView: %s%n", deobfSummary);

				List<NameSuggestion> samples = coldSugs.stream()
						.filter(NameSuggestion::currentLooksObfuscated)
						.sorted(Comparator.comparingInt((NameSuggestion s) -> cluePriority(s.clue()))
								.thenComparingInt(s -> -s.confidence()))
						.limit(15)
						.toList();
				for (NameSuggestion s : samples) {
					System.out.printf("    [%s %d%%] %s -> %s (%s)%n",
							s.clue().displayName(), s.confidence(), s.target().describe(), s.suggestedName(), s.reason());
				}
			} finally {
				workspace.close();
			}
		}
	}

	private static int cluePriority(@Nonnull NamingClue clue) {
		return switch (clue) {
			case PATTERN -> 0;
			case PROPAGATION -> 1;
			case STRING_CONSTANT -> 2;
			case EVENT -> 3;
			case MANIFEST -> 4;
			default -> 5;
		};
	}

	@Nonnull
	private static DeobfuscationStatus awaitView(@Nonnull Workspace workspace, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			DeobfuscationStatus status = viewService.getDeobfuscationStatus(workspace);
			if (status.phase() == DeobfuscationStatus.Phase.READY || status.phase() == DeobfuscationStatus.Phase.FAILED)
				return status;
			Thread.sleep(100);
		}
		return viewService.getDeobfuscationStatus(workspace);
	}

	@Nonnull
	private static Path resolveRealJarsDir() {
		Path local = Path.of("real-jars");
		if (Files.isDirectory(local))
			return local;
		return Path.of("..", "real-jars");
	}
}
