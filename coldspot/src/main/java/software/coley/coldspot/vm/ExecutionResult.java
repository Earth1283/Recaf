package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.tree.LabelNode;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.program.MethodKey;
import software.coley.coldspot.program.ObservedCallArgs;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Aggregated result of executing or analyzing a method in {@link ColdSpotVm}.
 *
 * @param returnValue
 * 		Joined return value across all reached return sites, or {@code null} for {@code void} methods
 * 		or methods that never returned normally.
 * @param finalHeap
 * 		Heap at normal return with statics joined across paths. Other objects are path-local.
 * @param producedValues
 * 		Joined value produced at each observed instruction site.
 * @param producedStrings
 * 		Constant {@link String} values observed across all reached executions at each site.
 * @param branchOutcomes
 * 		Observed outcomes for conditional jump instructions.
 * @param switchTargets
 * 		Feasible target labels observed for switch instructions.
 * @param reachedSites
 * 		All instruction sites reached during execution.
 * @param impureCallSites
 * 		Call sites observed to have side effects.
 * @param truncatedByBudget
 * 		{@code true} if execution hit {@link ColdConfig#maxSteps()}, {@link ColdConfig#maxCallDepth()},
 * 		or {@link ColdConfig#maxBranchVisits()}.
 * @param returnedNormally
 * 		Whether any path reached a normal return, including void returns.
 * @param exceptionalExit
 * 		Whether any path could escape via an uncaught exception.
 * @param externalEffects
 * 		Whether the execution could affect state outside the root method or its own class initializer.
 * @param stepsExecuted
 * 		Total bytecode instructions executed.
 */
public record ExecutionResult(
		@Nullable ColdValue returnValue,
		@Nonnull ColdHeap finalHeap,
		@Nonnull Map<InstructionSite, ColdValue> producedValues,
		@Nonnull Map<InstructionSite, String> producedStrings,
		@Nonnull Map<InstructionSite, BranchOutcome> branchOutcomes,
		@Nonnull Map<InstructionSite, Set<LabelNode>> switchTargets,
		@Nonnull Set<InstructionSite> reachedSites,
		@Nonnull Set<InstructionSite> impureCallSites,
		@Nonnull Set<MethodKey> calledMethods,
		@Nonnull Map<MethodKey, ObservedCallArgs> observedCallArgs,
		boolean truncatedByBudget,
		int stepsExecuted,
		boolean returnedNormally,
		boolean exceptionalExit,
		boolean externalEffects
) {
	/** Compatibility constructor for clients supplying instruction facts directly. */
	public ExecutionResult(ColdValue returnValue, ColdHeap finalHeap, Map<InstructionSite, ColdValue> producedValues,
	                       Map<InstructionSite, String> producedStrings, Map<InstructionSite, BranchOutcome> branchOutcomes,
	                       Map<InstructionSite, Set<LabelNode>> switchTargets, Set<InstructionSite> reachedSites,
	                       Set<InstructionSite> impureCallSites, Set<MethodKey> calledMethods,
	                       Map<MethodKey, ObservedCallArgs> observedCallArgs, boolean truncatedByBudget, int stepsExecuted) {
		this(returnValue, finalHeap, producedValues, producedStrings, branchOutcomes, switchTargets, reachedSites, impureCallSites,
				calledMethods, observedCallArgs, truncatedByBudget, stepsExecuted, returnValue != null, false, !impureCallSites.isEmpty());
	}

	public ExecutionResult {
		producedValues = Collections.unmodifiableMap(producedValues);
		producedStrings = Collections.unmodifiableMap(producedStrings);
		branchOutcomes = Collections.unmodifiableMap(branchOutcomes);
		Map<InstructionSite, Set<LabelNode>> frozenSwitches = new LinkedHashMap<>(switchTargets.size() * 2);
		for (Map.Entry<InstructionSite, Set<LabelNode>> entry : switchTargets.entrySet()) {
			frozenSwitches.put(entry.getKey(), Collections.unmodifiableSet(entry.getValue()));
		}
		switchTargets = Collections.unmodifiableMap(frozenSwitches);
		reachedSites = Collections.unmodifiableSet(reachedSites);
		impureCallSites = Collections.unmodifiableSet(impureCallSites);
		calledMethods = Collections.unmodifiableSet(calledMethods);
		observedCallArgs = Collections.unmodifiableMap(observedCallArgs);
	}

	/**
	 * @return {@code true} if the call at {@code site} had no observed side effects
	 * on static fields or pre-existing heap objects.
	 */
	public boolean isPureCall(@Nonnull InstructionSite site) {
		return !impureCallSites.contains(site);
	}

	/**
	 * @return Constant {@link String} produced at {@code site} across all observed paths, or {@code null}.
	 */
	@Nullable
	public String constantStringAt(@Nonnull InstructionSite site) {
		return producedStrings.get(site);
	}
}
