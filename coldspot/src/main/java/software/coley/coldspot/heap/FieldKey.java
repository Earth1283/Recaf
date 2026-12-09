package software.coley.coldspot.heap;

import jakarta.annotation.Nonnull;

/**
 * Key identifying a static field on {@link ColdHeap}.
 *
 * @param owner
 * 		Owning class internal name.
 * @param name
 * 		Field name.
 * @param desc
 * 		Field type descriptor.
 */
public record FieldKey(
		@Nonnull String owner,
		@Nonnull String name,
		@Nonnull String desc
) {
}
