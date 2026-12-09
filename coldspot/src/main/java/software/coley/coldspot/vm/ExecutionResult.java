package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/**
 * Aggregated result of executing or analyzing a method in {@link ColdSpotVm}.
 *
 * @param returnValue
 * 		Joined return value across all reached return sites, or {@code null} for {@code void} methods
 * 		or methods that never returned normally.
 * @param finalHeap
 * 		Heap state after execution (or the last completed path).
 * @param producedValues
 * 		Joined value produced at each observed instruction site.
 * @param branchOutcomes
 * 		Observed outcomes for conditional jump instructions.
 * @param reachedSites
 * 		All instruction sites reached during execution.
 * @param truncatedByBudget
 * 		{@code true} if execution hit {@link ColdConfig#maxSteps()}, {@link ColdConfig#maxCallDepth()},
 * 		or {@link ColdConfig#maxBranchVisits()}.
 * @param stepsExecuted
 * 		Total bytecode instructions executed.
 */
public record ExecutionResult(
		@Nullable ColdValue returnValue,
		@Nonnull ColdHeap finalHeap,
		@Nonnull Map<InstructionSite, ColdValue> producedValues,
		@Nonnull Map<InstructionSite, BranchOutcome> branchOutcomes,
		@Nonnull Set<InstructionSite> reachedSites,
		@Nonnull Set<InstructionSite> impureCallSites,
		boolean truncatedByBudget,
		int stepsExecuted
) {
	public ExecutionResult {
		producedValues = Collections.unmodifiableMap(producedValues);
		branchOutcomes = Collections.unmodifiableMap(branchOutcomes);
		reachedSites = Collections.unmodifiableSet(reachedSites);
		impureCallSites = Collections.unmodifiableSet(impureCallSites);
	}

	/**
	 * @return {@code true} if the call at {@code site} had no observed side effects
	 * on static fields or pre-existing heap objects.
	 */
	public boolean isPureCall(@Nonnull InstructionSite site) {
		return !impureCallSites.contains(site);
	}
}
