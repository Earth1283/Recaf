package software.coley.coldspot.value;

import jakarta.annotation.Nonnull;

/**
 * Identifies a specific bytecode instruction within a method.
 *
 * @param owner
 * 		Internal name of the owning class.
 * @param methodName
 * 		Method name.
 * @param methodDesc
 * 		Method descriptor.
 * @param insnIndex
 * 		Zero-based index in {@code MethodNode.instructions}.
 */
public record InstructionSite(
		@Nonnull String owner,
		@Nonnull String methodName,
		@Nonnull String methodDesc,
		int insnIndex
) {
	@Override
	public String toString() {
		return owner + "." + methodName + methodDesc + "@" + insnIndex;
	}
}
