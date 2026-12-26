package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.vm.ClassHierarchy;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Whole-program reachability, effectively-final statics and interprocedural argument propagation. */
public final class WholeProgramAnalyzer {
	public static final int DEFAULT_MAX_IPCP_WAVES = 8;

	private final ClassResolver resolver;
	private final ColdConfig config;
	private final int maxIpcpWaves;

	public WholeProgramAnalyzer(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config) {
		this(resolver, config, DEFAULT_MAX_IPCP_WAVES);
	}

	public WholeProgramAnalyzer(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config, int maxIpcpWaves) {
		this.resolver = resolver;
		this.config = config;
		this.maxIpcpWaves = Math.max(1, maxIpcpWaves);
	}

	@Nonnull
	public WholeProgramResult analyze(@Nonnull Collection<ClassNode> programClasses) {
		return analyze(programClasses, null);
	}

	@Nonnull
	public WholeProgramResult analyze(@Nonnull Collection<ClassNode> programClasses, @Nullable Set<MethodKey> explicitRoots) {
		return analyze(new ProgramIndex(programClasses, explicitRoots, () -> false), true);
	}

	/**
	 * Compute facts for optimization without retaining all per-instruction values, provenance DAGs and heaps.
	 * Only methods that can contribute specialized arguments need to be interpreted in this phase.
	 */
	@Nonnull
	public WholeProgramResult analyzeSummary(@Nonnull Collection<ClassNode> programClasses,
	                                         @Nonnull BooleanSupplier cancelled) {
		return analyzeSummary(programClasses, null, cancelled);
	}

	@Nonnull
	public WholeProgramResult analyzeSummary(@Nonnull Collection<ClassNode> programClasses,
	                                         @Nullable Set<MethodKey> explicitRoots, @Nonnull BooleanSupplier cancelled) {
		return analyze(new ProgramIndex(programClasses, explicitRoots, cancelled), false);
	}

	private WholeProgramResult analyze(ProgramIndex index, boolean collectResults) {
		ColdSpotVm vm = new ColdSpotVm(resolver, config, collectResults);
		Map<FieldKey, Object> constants = computeConstantStaticFields(index, new ColdSpotVm(resolver, config, false));
		ColdHeap initialHeap = ColdHeap.withStaticConstants(constants);
		Set<MethodKey> reachable = index.reachable();
		Set<MethodKey> dead = new LinkedHashSet<>(index.internal);
		dead.removeAll(reachable);

		Set<MethodKey> candidates = new HashSet<>(index.internal);
		candidates.removeAll(index.indirect);
		candidates.removeAll(index.initializedFrom);
		candidates.removeIf(key -> key.name().startsWith("<") || !hasCode(index.methods.get(key)));

		Map<MethodKey, ExecutionResult> results = new LinkedHashMap<>();
		Map<MethodKey, ObservedCallArgs> specialized = new LinkedHashMap<>();
		Set<MethodKey> truncated = new LinkedHashSet<>();
		Map<MethodKey, Map<MethodKey, ObservedCallArgs>> byCaller = new HashMap<>();
		Set<MethodKey> blocked = new HashSet<>();
		for (var entry : index.methods.entrySet()) {
			index.checkCancellation();
			MethodKey key = entry.getKey();
			MethodNode method = entry.getValue();
			if (key.name().equals("<clinit>") || !hasCode(method)) continue;
			Set<MethodKey> calls = index.calls.getOrDefault(key, Set.of());
			if (!collectResults && calls.stream().noneMatch(candidates::contains)) continue;
			ColdHeap heap = index.initializedFrom.contains(key) ? new ColdHeap() : initialHeap.copy();
			ExecutionResult result = vm.analyzeMethodWithHeap(index.classes.get(key.owner()), method, null, heap);
			if (collectResults) results.put(key, result);
			if (result.truncatedByBudget()) {
				truncated.add(key);
				blocked.addAll(calls);
			} else {
				for (MethodKey callee : calls) {
					if (!candidates.contains(callee)) continue;
					ObservedCallArgs args = result.observedCallArgs().get(callee);
					if (args == null) blocked.add(callee);
					else byCaller.computeIfAbsent(key, ignored -> new HashMap<>()).put(callee, args);
				}
			}
		}

		// Replace a caller's earlier TOP observations when it becomes more precise. Joining new
		// observations into the old TOP forever would prevent propagation through a chain of helpers.
		for (int wave = 0; wave < maxIpcpWaves; wave++) {
			Map<MethodKey, ObservedCallArgs> joined = new HashMap<>();
			for (var edges : byCaller.values())
				edges.forEach((target, args) -> joined.merge(target, args, ObservedCallArgs::join));
			boolean changed = false;
			for (MethodKey key : candidates) {
				index.checkCancellation();
				ObservedCallArgs args = joined.get(key);
				if (blocked.contains(key) || args == null || !args.hasAnyRefinement() || args.equals(specialized.get(key)))
					continue;
				MethodNode method = index.methods.get(key);
				ExecutionResult result = vm.analyzeMethodWithHeap(index.classes.get(key.owner()), method, args, initialHeap.copy());
				if (result.truncatedByBudget()) {
					// Retain the previous, less specialized evidence for this method and all its callees.
					blocked.add(key);
					truncated.add(key);
					continue;
				}
				specialized.put(key, args);
				truncated.remove(key);
				if (collectResults) results.put(key, result);
				Map<MethodKey, ObservedCallArgs> edges = byCaller.get(key);
				if (edges != null) {
					edges.replaceAll((target, previous) -> result.observedCallArgs().getOrDefault(target, previous));
					changed = true;
				}
			}
			if (!changed) break;
		}

		return new WholeProgramResult(results, specialized, constants, reachable, dead, index.deadFields(reachable),
				truncated, index.initializedFrom);
	}

	private static boolean hasCode(MethodNode method) {
		return (method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0 &&
				method.instructions != null && method.instructions.size() > 0;
	}

	private static Map<FieldKey, Object> computeConstantStaticFields(ProgramIndex index, ColdSpotVm vm) {
		Map<FieldKey, Object> constants = new LinkedHashMap<>();
		for (ClassNode cn : index.classes.values()) {
			index.checkCancellation();
			// A replaced GETSTATIC must not suppress observable initialization of a superclass.
			if (!cn.interfaces.isEmpty() || cn.superName != null && !"java/lang/Object".equals(cn.superName)) continue;
			MethodNode init = ClassHierarchy.findMethod(cn, "<clinit>", "()V");
			ExecutionResult result = null;
			if (init != null) {
				if (!hasCode(init) || cn.fields.stream().noneMatch(WholeProgramAnalyzer::candidateField)) continue;
				result = vm.execute(cn, init, List.of());
				if (result.truncatedByBudget() || !result.returnedNormally() || result.exceptionalExit() || result.externalEffects())
					continue;
			}
			for (FieldNode field : cn.fields) {
				if (!candidateField(field)) continue;
				FieldKey key = new FieldKey(cn.name, field.name, field.desc);
				if (index.mutated.contains(key)) continue;
				Object value = field.value;
				if (result != null) {
					if (!result.finalHeap().hasStaticField(key)) continue;
					value = extractConstant(result.finalHeap().getStaticField(key), result.finalHeap());
				}
				if (value instanceof Integer || value instanceof Long || value instanceof Float
						|| value instanceof Double || value instanceof String) constants.put(key, value);
			}
		}
		return constants;
	}

	private static boolean candidateField(FieldNode field) {
		return (field.access & (Opcodes.ACC_STATIC | Opcodes.ACC_VOLATILE)) == Opcodes.ACC_STATIC &&
				(field.access & (Opcodes.ACC_FINAL | Opcodes.ACC_PRIVATE)) != 0;
	}

	private static Object extractConstant(ColdValue value, ColdHeap heap) {
		return switch (value) {
			case ColdValue.ConcreteInt i -> i.value();
			case ColdValue.ConcreteLong l -> l.value();
			case ColdValue.ConcreteFloat f -> f.value();
			case ColdValue.ConcreteDouble d -> d.value();
			case ColdValue.ObjectRef ref when heap.getObject(ref.heapId()) instanceof HeapObject.HeapString s -> s.value();
			default -> null;
		};
	}
}
