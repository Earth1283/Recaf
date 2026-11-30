package software.coley.recaf.services.analysis.entry;

import jakarta.annotation.Nonnull;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.path.PathNodes;
import software.coley.recaf.services.analysis.plugin.PluginLifecycle;
import software.coley.recaf.services.analysis.plugin.PluginLifecycle.Declaration;
import software.coley.recaf.services.analysis.plugin.PluginLifecycle.Target;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Shared discovery for platforms with onLoad, onEnable, and onDisable callbacks.
 */
final class PluginLifecycleEntryPoints {
	private PluginLifecycleEntryPoints() {}

	@Nonnull
	static List<EntryPoint> discover(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
	                                 @Nonnull InheritanceGraph graph, @Nonnull EntryPointKind kind, @Nonnull String baseClass,
	                                 @Nonnull Set<String> manifestMainClasses) {
		List<EntryPoint> entries = new ArrayList<>();
		Set<JvmClassInfo> manifestHierarchy = Collections.newSetFromMap(new IdentityHashMap<>());
		resource.jvmAllClassBundleStream().forEach(bundle -> bundle.forEach(cls -> {
			if (!manifestMainClasses.contains(cls.getName()))
				return;
			Declaration main = new Declaration(bundle, cls);
			List<Declaration> hierarchy = PluginLifecycle.hierarchy(resource, main);
			hierarchy.forEach(declaration -> manifestHierarchy.add(declaration.owner()));

			boolean hasDeclaredCallback = false;
			for (Target target : PluginLifecycle.methods(hierarchy)) {
				EntryPoint entry = entryPoint(workspace, resource, kind, target);
				if (!entries.contains(entry))
					entries.add(entry);
				hasDeclaredCallback |= target.declaration().owner() == cls;
			}
			if (!hasDeclaredCallback)
				entries.add(new EntryPoint(kind, PathNodes.classPath(workspace, resource, bundle, cls), null));
		}));

		resource.jvmAllClassBundleStream().forEach(bundle -> bundle.forEach(cls -> {
			// The manifest establishes the callbacks for its entire chain of superclasses.
			if (manifestHierarchy.contains(cls) || baseClass.equals(cls.getName()))
				return;
			List<Target> methods = PluginLifecycle.methods(List.of(new Declaration(bundle, cls)));
			if (!methods.isEmpty() && graph.isAssignableFrom(baseClass, cls.getName()))
				for (Target target : methods)
					entries.add(entryPoint(workspace, resource, kind, target));
		}));
		return entries;
	}

	@Nonnull
	private static EntryPoint entryPoint(@Nonnull Workspace workspace, @Nonnull WorkspaceResource resource,
	                                     @Nonnull EntryPointKind kind, @Nonnull Target target) {
		Declaration declaration = target.declaration();
		ClassPathNode path = PathNodes.classPath(workspace, resource, declaration.bundle(), declaration.owner());
		return new EntryPoint(kind, path, path.child(target.method()));
	}
}
