package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.vm.ExecutionResult;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Extracts interprocedural backward program slices from ColdSpot {@link ExecutionResult}s
 * using value provenance DAGs.
 */
public final class InterproceduralSlicer {
	private InterproceduralSlicer() {
	}

	/**
	 * Computes the backward slice of all {@link InstructionSite}s that contributed
	 * to the method's return value.
	 *
	 * @param result
	 * 		Execution result.
	 *
	 * @return Ordered set of contributing instruction sites across all called methods.
	 */
	@Nonnull
	public static Set<InstructionSite> sliceReturnValue(@Nonnull ExecutionResult result) {
		ColdValue ret = result.returnValue();
		if (ret == null) {
			return Collections.emptySet();
		}
		return ret.provenance().collectSlice();
	}

	/**
	 * Computes the backward slice of all {@link InstructionSite}s that contributed
	 * to the value produced at {@code site}.
	 *
	 * @param result
	 * 		Execution result.
	 * @param site
	 * 		Target instruction site.
	 *
	 * @return Ordered set of contributing instruction sites.
	 */
	@Nonnull
	public static Set<InstructionSite> sliceAt(@Nonnull ExecutionResult result, @Nonnull InstructionSite site) {
		ColdValue value = result.producedValues().get(site);
		if (value == null) {
			return Collections.emptySet();
		}
		return value.provenance().collectSlice();
	}

	/**
	 * Groups a set of {@link InstructionSite}s by {@code owner + "." + methodName + methodDesc}.
	 *
	 * @param slice
	 * 		Slice sites.
	 *
	 * @return Map of method signature to instruction indices.
	 */
	@Nonnull
	public static Map<String, Set<Integer>> groupByMethod(@Nonnull Set<InstructionSite> slice) {
		Map<String, Set<Integer>> grouped = new LinkedHashMap<>();
		for (InstructionSite site : slice) {
			String key = site.owner() + "." + site.methodName() + site.methodDesc();
			grouped.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(site.insnIndex());
		}
		return grouped;
	}
}
