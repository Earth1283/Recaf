package software.coley.coldspot.vm;

/**
 * Termination and execution budgets for {@link ColdSpotVm}.
 *
 * @param maxSteps
 * 		Maximum total bytecode instructions executed before aborting.
 * @param maxCallDepth
 * 		Maximum call stack depth.
 * @param maxBranchVisits
 * 		Maximum number of times a single conditional branch site may be visited/forked.
 * @param autoRunClinit
 * 		Whether to automatically execute {@code <clinit>} on first class access.
 */
public record ColdConfig(
		int maxSteps,
		int maxCallDepth,
		int maxBranchVisits,
		boolean autoRunClinit
) {
	/**
	 * Default budget suitable for typical obfuscated methods and decryptors.
	 */
	public static final ColdConfig DEFAULT = new ColdConfig(20_000, 32, 64, true);
}
