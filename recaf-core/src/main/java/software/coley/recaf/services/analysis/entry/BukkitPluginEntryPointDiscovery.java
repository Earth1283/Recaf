package software.coley.recaf.services.analysis.entry;

import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import software.coley.recaf.services.analysis.plugin.MinecraftPluginAnalysisService;
import software.coley.recaf.services.analysis.plugin.MinecraftPluginPlatform;
import software.coley.recaf.services.analysis.plugin.PluginLifecycle;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.inheritance.InheritanceGraphService;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovery process for locating entry points in Bukkit plugins.
 * <p>
 * A class is considered a plugin if it extends {@code JavaPlugin}, <i>or</i> if it is the {@code main} class declared
 * in the {@code plugin.yml} / {@code paper-plugin.yml} of the resource. Either signal is enough, which keeps discovery
 * working when the class hierarchy is incomplete and when the manifest points to an unusual base class.
 *
 * @author TheWakz
 * @see <a href="https://docs.papermc.io/paper/dev/how-do-plugins-work/#plugin-lifecycle">Bukkit plugin entry points</a>
 */
@ApplicationScoped
public class BukkitPluginEntryPointDiscovery implements EntryPointDiscovery {
	private final InheritanceGraphService inheritanceGraphService;
	private final MinecraftPluginAnalysisService pluginAnalysisService;

	@Inject
	public BukkitPluginEntryPointDiscovery(@Nonnull InheritanceGraphService inheritanceGraphService,
	                                       @Nonnull MinecraftPluginAnalysisService pluginAnalysisService) {
		this.inheritanceGraphService = inheritanceGraphService;
		this.pluginAnalysisService = pluginAnalysisService;
	}

	@Nonnull
	@Override
	public EntryPointKind kind() {
		return EntryPointKind.MC_BUKKIT_PLUGIN_INIT;
	}

	@Nonnull
	@Override
	public List<EntryPoint> findEntryPoints(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource) {
		InheritanceGraph graph = inheritanceGraphService.getOrCreateInheritanceGraph(workspace);
		Set<String> manifestMainClasses = findManifestMainClasses(workspace, resource);
		return PluginLifecycleEntryPoints.discover(workspace, resource, graph, kind(), PluginLifecycle.JAVA_PLUGIN,
				manifestMainClasses);
	}

	@Nonnull
	private Set<String> findManifestMainClasses(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource) {
		Set<String> mainClasses = new HashSet<>();
		pluginAnalysisService.findManifests(workspace, resource).forEach(located -> {
			MinecraftPluginPlatform platform = located.manifest().platform();
			String mainClass = located.manifest().mainClass();
			if (mainClass != null && (platform == MinecraftPluginPlatform.BUKKIT || platform == MinecraftPluginPlatform.PAPER))
				mainClasses.add(mainClass);
		});
		return mainClasses;
	}
}
