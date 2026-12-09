package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;

/**
 * Observed control-flow outcomes for a conditional branch instruction.
 */
public enum BranchOutcome {
	NEVER_REACHED,
	ALWAYS_TAKEN,
	ALWAYS_FALLTHROUGH,
	BOTH;

	/**
	 * Combines two observed outcomes for the same branch instruction.
	 */
	@Nonnull
	public BranchOutcome merge(@Nonnull BranchOutcome other) {
		if (this == NEVER_REACHED)
			return other;
		if (other == NEVER_REACHED)
			return this;
		if (this == other)
			return this;
		return BOTH;
	}
}
