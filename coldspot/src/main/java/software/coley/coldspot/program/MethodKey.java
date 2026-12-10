package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;

/**
 * Unique identifier for a JVM method: {@code owner + "." + name + desc}.
 */
public record MethodKey(@Nonnull String owner, @Nonnull String name, @Nonnull String desc) {
	@Nonnull
	@Override
	public String toString() {
		return owner + "." + name + desc;
	}
}
