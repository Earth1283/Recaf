package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import software.coley.coldspot.jar.ColdSpotJar;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Simple in-memory {@link ClassResolver} backed by a {@link Map}.
 */
public final class MapClassResolver implements ClassResolver {
	private final Map<String, ClassNode> classes = new LinkedHashMap<>();

	/** Register a JAR's base classes, keeping embedded archives and versioned variants isolated. */
	@Nonnull
	public MapClassResolver addJar(@Nonnull Path jar) throws IOException {
		ColdSpotJar.read(jar).classes().forEach(this::addClass);
		return this;
	}

	/** All registered definitions in insertion order. */
	@Nonnull
	public Collection<ClassNode> classes() {
		return Collections.unmodifiableCollection(classes.values());
	}

	/**
	 * Registers an already-parsed {@link ClassNode}.
	 */
	@Nonnull
	public MapClassResolver addClass(@Nonnull ClassNode node) {
		classes.put(node.name, node);
		return this;
	}

	/**
	 * Parses raw classfile bytes into a {@link ClassNode} and registers it.
	 */
	@Nonnull
	public MapClassResolver addClass(@Nonnull byte[] bytecode) {
		ClassReader reader = new ClassReader(bytecode);
		ClassNode node = new ClassNode();
		reader.accept(node, 0);
		return addClass(node);
	}

	/**
	 * Loads the bytecode for a {@link Class} from its classloader resource and registers it.
	 */
	@Nonnull
	public MapClassResolver addClass(@Nonnull Class<?> clazz) throws IOException {
		String resource = "/" + clazz.getName().replace('.', '/') + ".class";
		try (InputStream in = clazz.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IOException("Class bytecode resource not found: " + resource);
			}
			return addClass(in.readAllBytes());
		}
	}

	@Nullable
	@Override
	public ClassNode resolve(@Nonnull String internalName) {
		return classes.get(internalName);
	}
}
