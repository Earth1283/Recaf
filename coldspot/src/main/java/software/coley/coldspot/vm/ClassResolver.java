package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.tree.ClassNode;

/**
 * Resolves internal JVM class names (e.g. {@code "java/lang/String"}) to ASM {@link ClassNode}s.
 */
@FunctionalInterface
public interface ClassResolver {
	/**
	 * @param internalName
	 * 		Internal class name (slash-separated).
	 *
	 * @return Resolved {@link ClassNode}, or {@code null} if not available.
	 */
	@Nullable
	ClassNode resolve(@Nonnull String internalName);
}
