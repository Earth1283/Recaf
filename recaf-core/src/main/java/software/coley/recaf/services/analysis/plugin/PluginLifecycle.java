package software.coley.recaf.services.analysis.plugin;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.bundle.VersionedJvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves Bukkit and Bungee lifecycle methods declared in a plugin's own resource.
 */
public final class PluginLifecycle {
	public static final String JAVA_PLUGIN = "org/bukkit/plugin/java/JavaPlugin";
	public static final String BUNGEE_PLUGIN = "net/md_5/bungee/api/plugin/Plugin";
	private static final List<String> NAMES = List.of("onLoad", "onEnable", "onDisable");

	private PluginLifecycle() {}

	/**
	 * @param resource
	 * 		Resource that contains the entry class.
	 * @param entryClass
	 * 		Class named by the manifest.
	 *
	 * @return Entry class followed by its available plugin superclasses, nearest first.
	 */
	@Nonnull
	public static List<Declaration> hierarchy(@Nonnull WorkspaceResource resource, @Nonnull Declaration entryClass) {
		List<Declaration> hierarchy = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		Declaration current = entryClass;
		while (current != null && seen.add(current.owner().getName())) {
			hierarchy.add(current);
			String parent = current.owner().getSuperName();
			if (parent == null || parent.equals("java/lang/Object") || parent.equals(JAVA_PLUGIN) || parent.equals(BUNGEE_PLUGIN))
				break;
			current = findDeclaration(resource, entryClass.bundle(), parent);
		}
		return hierarchy;
	}

	/**
	 * @param hierarchy
	 * 		Declarations ordered from the entry class to its ancestors.
	 *
	 * @return Nearest public instance method with the lifecycle descriptor for each lifecycle name.
	 */
	@Nonnull
	public static List<Target> methods(@Nonnull List<Declaration> hierarchy) {
		List<Target> methods = new ArrayList<>(NAMES.size());
		for (String name : NAMES) {
			for (Declaration declaration : hierarchy) {
				MethodMember method = declaration.owner().getDeclaredMethod(name, "()V");
				if (method != null && method.hasPublicModifier() && !method.hasStaticModifier()) {
					methods.add(new Target(declaration, method));
					break;
				}
			}
		}
		return methods;
	}

	@Nullable
	private static Declaration findDeclaration(@Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle entryBundle,
	                                           @Nonnull String name) {
		if (entryBundle instanceof VersionedJvmClassBundle versioned) {
			for (VersionedJvmClassBundle bundle : resource.getVersionedJvmClassBundles()
					.headMap(versioned.version(), true).descendingMap().values()) {
				JvmClassInfo owner = bundle.get(name);
				if (owner != null)
					return new Declaration(bundle, owner);
			}
		}

		for (JvmClassBundle bundle : resource.jvmClassBundles()) {
			JvmClassInfo owner = bundle.get(name);
			if (owner != null)
				return new Declaration(bundle, owner);
		}
		return null;
	}

	/**
	 * @param bundle Bundle containing the class.
	 * @param owner Declaring class.
	 */
	public record Declaration(@Nonnull JvmClassBundle bundle, @Nonnull JvmClassInfo owner) {}

	/**
	 * @param declaration Owning declaration.
	 * @param method Lifecycle method.
	 */
	public record Target(@Nonnull Declaration declaration, @Nonnull MethodMember method) {}
}
