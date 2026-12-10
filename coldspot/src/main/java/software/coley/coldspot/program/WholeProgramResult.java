package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.vm.ExecutionResult;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/**
 * Aggregated result of a whole-program ColdSpot analysis.
 */
public record WholeProgramResult(
		@Nonnull Map<MethodKey, ExecutionResult> methodResults,
		@Nonnull Map<MethodKey, ObservedCallArgs> specializedArguments,
		@Nonnull Map<FieldKey, Object> constantStaticFields,
		@Nonnull Set<MethodKey> reachableMethods,
		@Nonnull Set<MethodKey> deadMethods,
		@Nonnull Set<FieldKey> deadStaticFields,
		@Nonnull Set<MethodKey> truncatedMethods
) {
	public WholeProgramResult {
		methodResults = Collections.unmodifiableMap(methodResults);
		specializedArguments = Collections.unmodifiableMap(specializedArguments);
		constantStaticFields = Collections.unmodifiableMap(constantStaticFields);
		reachableMethods = Collections.unmodifiableSet(reachableMethods);
		deadMethods = Collections.unmodifiableSet(deadMethods);
		deadStaticFields = Collections.unmodifiableSet(deadStaticFields);
		truncatedMethods = Collections.unmodifiableSet(truncatedMethods);
	}
}
