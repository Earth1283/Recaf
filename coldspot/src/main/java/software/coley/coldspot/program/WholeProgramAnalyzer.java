package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Performs cross-program (whole-program) ColdSpot analysis:
 * <ul>
 *     <li>Effectively-final static field constant extraction from {@code <clinit>} and {@code ConstantValue}</li>
 *     <li>Interprocedural Constant Propagation (IPCP) by joining call-site arguments across the program</li>
 *     <li>Whole-program reachability for dead method and dead static field detection</li>
 * </ul>
 */
public final class WholeProgramAnalyzer {
	public static final int DEFAULT_MAX_IPCP_WAVES = 8;
	private static final int MAX_METHOD_INSNS = 4_000;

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
	public WholeProgramResult analyze(
			@Nonnull Collection<ClassNode> programClasses,
			@Nullable Set<MethodKey> explicitRoots
	) {
		return analyze(programClasses, explicitRoots, true, () -> false);
	}

	/**
	 * Computes whole-program facts without collecting per-instruction execution results.
	 *
	 * @param programClasses
	 * 		Classes in the program.
	 * @param cancelled
	 * 		Whether to stop analyzing the program.
	 * @return Whole-program facts with an empty {@link WholeProgramResult#methodResults()}.
	 * @throws CancellationException
	 * 		If cancellation is requested during analysis.
	 */
	@Nonnull
	public WholeProgramResult analyzeSummary(@Nonnull Collection<ClassNode> programClasses,
	                                         @Nonnull BooleanSupplier cancelled) {
		return analyze(programClasses, null, false, cancelled);
	}

	@Nonnull
	private WholeProgramResult analyze(@Nonnull Collection<ClassNode> programClasses,
	                                    @Nullable Set<MethodKey> explicitRoots, boolean collectMethodResults,
	                                    @Nonnull BooleanSupplier cancelled) {
		Map<String, ClassNode> classMap = new LinkedHashMap<>();
		Map<MethodKey, MethodNode> methodMap = new LinkedHashMap<>();
		for (ClassNode cn : programClasses) {
			checkCancellation(cancelled);
			classMap.put(cn.name, cn);
			for (MethodNode mn : cn.methods) {
				methodMap.put(new MethodKey(cn.name, mn.name, mn.desc), mn);
			}
		}

		// 1. Scan syntactic writes, reads, calls, touched classes, and reflection
		Set<FieldKey> mutatedStaticFields = new HashSet<>();
		Set<String> classesWithDeclaredReflection = new HashSet<>();
		boolean anyDeclaredReflection = false;
		Map<MethodKey, Set<MethodKey>> syntacticCalls = new HashMap<>();
		Map<MethodKey, Set<FieldKey>> syntacticStaticReads = new HashMap<>();
		Map<MethodKey, Set<String>> syntacticTouchedClasses = new HashMap<>();

		for (ClassNode cn : programClasses) {
			for (MethodNode mn : cn.methods) {
				checkCancellation(cancelled);
				MethodKey mKey = new MethodKey(cn.name, mn.name, mn.desc);
				Set<MethodKey> calls = new LinkedHashSet<>();
				Set<FieldKey> reads = new LinkedHashSet<>();
				Set<String> touched = new LinkedHashSet<>();
				syntacticCalls.put(mKey, calls);
				syntacticStaticReads.put(mKey, reads);
				syntacticTouchedClasses.put(mKey, touched);

				if (mn.instructions == null) {
					continue;
				}
				boolean isClinit = "<clinit>".equals(mn.name);
				for (AbstractInsnNode insn : mn.instructions) {
					int op = insn.getOpcode();
					if (insn instanceof FieldInsnNode fi) {
						FieldKey fKey = new FieldKey(fi.owner, fi.name, fi.desc);
						if (op == Opcodes.PUTSTATIC && !(isClinit && cn.name.equals(fi.owner))) {
							mutatedStaticFields.add(fKey);
						} else if (op == Opcodes.GETSTATIC) {
							reads.add(fKey);
						}
						if (op == Opcodes.GETSTATIC || op == Opcodes.PUTSTATIC) {
							touched.add(fi.owner);
						}
					} else if (insn instanceof MethodInsnNode mi) {
						calls.add(new MethodKey(mi.owner, mi.name, mi.desc));
						if (op == Opcodes.INVOKESTATIC) {
							touched.add(mi.owner);
						}
						if ("java/lang/Class".equals(mi.owner)
								&& (mi.name.equals("getDeclaredMethod") || mi.name.equals("getDeclaredMethods")
								|| mi.name.equals("getDeclaredField") || mi.name.equals("getDeclaredFields"))) {
							classesWithDeclaredReflection.add(cn.name);
							anyDeclaredReflection = true;
						} else if ("java/lang/invoke/MethodHandles$Lookup".equals(mi.owner)
								&& (mi.name.startsWith("find") || mi.name.startsWith("unreflect"))) {
							classesWithDeclaredReflection.add(cn.name);
							anyDeclaredReflection = true;
						}
					} else if (op == Opcodes.NEW && insn instanceof TypeInsnNode ti) {
						touched.add(ti.desc);
					}
				}
			}
		}

		// 2. Extract effectively-final static field constants
		ColdSpotVm vm = new ColdSpotVm(resolver, config, collectMethodResults);
		Map<FieldKey, Object> constantStaticFields = computeConstantStaticFields(programClasses, vm, mutatedStaticFields, cancelled);
		ColdHeap initialHeap = ColdHeap.withStaticConstants(constantStaticFields);

		// 3. Classify roots vs internal specializable/prunable methods
		Set<MethodKey> roots = new LinkedHashSet<>();
		Set<MethodKey> internalMethods = new LinkedHashSet<>();
		if (explicitRoots != null) {
			for (MethodKey root : explicitRoots) {
				if (methodMap.containsKey(root)) {
					roots.add(root);
				}
			}
			for (Map.Entry<MethodKey, MethodNode> entry : methodMap.entrySet()) {
				MethodKey key = entry.getKey();
				if (!roots.contains(key) && !"<clinit>".equals(key.name())) {
					internalMethods.add(key);
				}
			}
		} else {
			for (ClassNode cn : programClasses) {
				boolean hasRefl = classesWithDeclaredReflection.contains(cn.name);
				for (MethodNode mn : cn.methods) {
					MethodKey key = new MethodKey(cn.name, mn.name, mn.desc);
					if (isOpenWorldRoot(cn, mn, hasRefl, anyDeclaredReflection)) {
						roots.add(key);
					} else {
						internalMethods.add(key);
					}
				}
			}
		}

		// 4. Pass 1: Analyze all non-<clinit> methods with TOP args + constantStaticFields
		Map<MethodKey, ExecutionResult> methodResults = new LinkedHashMap<>();
		Map<MethodKey, Set<MethodKey>> observedCalls = new HashMap<>();
		Set<MethodKey> truncatedMethods = new LinkedHashSet<>();
		Map<MethodKey, ObservedCallArgs> joinedCallArgs = new HashMap<>();
		Set<MethodKey> calledByTruncated = new HashSet<>();

		for (ClassNode cn : programClasses) {
			for (MethodNode mn : cn.methods) {
				checkCancellation(cancelled);
				MethodKey key = new MethodKey(cn.name, mn.name, mn.desc);
				if (!isAnalyzable(mn)) {
					if (!"<clinit>".equals(mn.name) && (mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0) {
						truncatedMethods.add(key);
						calledByTruncated.addAll(syntacticCalls.getOrDefault(key, Set.of()));
					}
					continue;
				}
				ExecutionResult res = vm.analyzeMethodWithHeap(cn, mn, null, initialHeap.copy());
				if (collectMethodResults) {
					methodResults.put(key, res);
				}
				if (res.truncatedByBudget()) {
					observedCalls.remove(key);
					truncatedMethods.add(key);
					calledByTruncated.addAll(syntacticCalls.getOrDefault(key, Set.of()));
				} else {
					observedCalls.put(key, res.calledMethods());
					for (Map.Entry<MethodKey, ObservedCallArgs> callEntry : res.observedCallArgs().entrySet()) {
						joinedCallArgs.merge(callEntry.getKey(), callEntry.getValue(), ObservedCallArgs::join);
					}
				}
			}
		}

		// 5. Pass 2 (IPCP): Re-analyze internal methods whose callers provide refined argument domains
		Map<MethodKey, ObservedCallArgs> specializedArguments = new LinkedHashMap<>();
		for (int wave = 0; wave < maxIpcpWaves; wave++) {
			boolean anyWaveUpdate = false;
			Map<MethodKey, ObservedCallArgs> nextWaveArgs = new HashMap<>(joinedCallArgs);
			for (MethodKey key : internalMethods) {
				checkCancellation(cancelled);
				if (calledByTruncated.contains(key)) {
					continue;
				}
				ObservedCallArgs obs = joinedCallArgs.get(key);
				if (obs == null || !obs.hasAnyRefinement()) {
					continue;
				}
				if (obs.equals(specializedArguments.get(key))) {
					continue;
				}
				ClassNode cn = classMap.get(key.owner());
				MethodNode mn = methodMap.get(key);
				if (cn == null || mn == null || !isAnalyzable(mn)) {
					continue;
				}
				specializedArguments.put(key, obs);
				ExecutionResult specialized = vm.analyzeMethodWithHeap(cn, mn, obs, initialHeap.copy());
				if (collectMethodResults) {
					methodResults.put(key, specialized);
				}
				anyWaveUpdate = true;
				if (specialized.truncatedByBudget()) {
					observedCalls.remove(key);
					truncatedMethods.add(key);
					calledByTruncated.addAll(syntacticCalls.getOrDefault(key, Set.of()));
				} else {
					observedCalls.put(key, specialized.calledMethods());
					for (Map.Entry<MethodKey, ObservedCallArgs> callEntry : specialized.observedCallArgs().entrySet()) {
						nextWaveArgs.merge(callEntry.getKey(), callEntry.getValue(), ObservedCallArgs::join);
					}
				}
			}
			joinedCallArgs = nextWaveArgs;
			if (!anyWaveUpdate) {
				break;
			}
		}

		// 6. Whole-program reachability BFS from roots
		Set<MethodKey> reachableMethods = new LinkedHashSet<>();
		ArrayDeque<MethodKey> queue = new ArrayDeque<>(roots);
		while (!queue.isEmpty()) {
			checkCancellation(cancelled);
			MethodKey cur = queue.poll();
			if (!reachableMethods.add(cur)) {
				continue;
			}
			// Mark owning class <clinit> reachable if present
			MethodKey ownerClinit = new MethodKey(cur.owner(), "<clinit>", "()V");
			if (methodMap.containsKey(ownerClinit) && !reachableMethods.contains(ownerClinit)) {
				queue.add(ownerClinit);
			}
			for (String touchedClass : syntacticTouchedClasses.getOrDefault(cur, Set.of())) {
				MethodKey clinitKey = new MethodKey(touchedClass, "<clinit>", "()V");
				if (methodMap.containsKey(clinitKey) && !reachableMethods.contains(clinitKey)) {
					queue.add(clinitKey);
				}
			}

			Set<MethodKey> callees = observedCalls.get(cur);
			if (callees == null) {
				callees = syntacticCalls.getOrDefault(cur, Set.of());
			}
			for (MethodKey callee : callees) {
				if (methodMap.containsKey(callee) && !reachableMethods.contains(callee)) {
					queue.add(callee);
				}
			}
		}

		Set<MethodKey> deadMethods = new LinkedHashSet<>();
		for (MethodKey internal : internalMethods) {
			if (!reachableMethods.contains(internal) && !calledByTruncated.contains(internal)) {
				deadMethods.add(internal);
			}
		}

		// 7. Dead private static fields (never read outside their own <clinit> by any reachable or truncated method)
		Set<FieldKey> liveReadFields = new HashSet<>();
		for (MethodKey m : reachableMethods) {
			for (FieldKey read : syntacticStaticReads.getOrDefault(m, Set.of())) {
				if (!("<clinit>".equals(m.name()) && m.owner().equals(read.owner()))) {
					liveReadFields.add(read);
				}
			}
		}
		for (MethodKey t : truncatedMethods) {
			liveReadFields.addAll(syntacticStaticReads.getOrDefault(t, Set.of()));
		}

		Set<FieldKey> deadStaticFields = new LinkedHashSet<>();
		for (ClassNode cn : programClasses) {
			if (classesWithDeclaredReflection.contains(cn.name)) {
				continue;
			}
			for (FieldNode fn : cn.fields) {
				if ((fn.access & Opcodes.ACC_STATIC) != 0 && (fn.access & Opcodes.ACC_PRIVATE) != 0) {
					FieldKey fKey = new FieldKey(cn.name, fn.name, fn.desc);
					if (!liveReadFields.contains(fKey)) {
						deadStaticFields.add(fKey);
					}
				}
			}
		}

		return new WholeProgramResult(
				methodResults,
				specializedArguments,
				constantStaticFields,
				reachableMethods,
				deadMethods,
				deadStaticFields,
				truncatedMethods
		);
	}

	private static void checkCancellation(@Nonnull BooleanSupplier cancelled) {
		if (cancelled.getAsBoolean()) {
			throw new CancellationException();
		}
	}

	@Nonnull
	private static Map<FieldKey, Object> computeConstantStaticFields(
			@Nonnull Collection<ClassNode> programClasses,
			@Nonnull ColdSpotVm vm,
			@Nonnull Set<FieldKey> mutatedStaticFields,
			@Nonnull BooleanSupplier cancelled
	) {
		Map<FieldKey, Object> constants = new LinkedHashMap<>();
		for (ClassNode cn : programClasses) {
			checkCancellation(cancelled);
			for (FieldNode fn : cn.fields) {
				if ((fn.access & Opcodes.ACC_STATIC) != 0 && fn.value != null) {
					FieldKey key = new FieldKey(cn.name, fn.name, fn.desc);
					if (!mutatedStaticFields.contains(key) && isSupportedConstantValue(fn.value)) {
						constants.put(key, fn.value);
					}
				}
			}

			MethodNode clinit = null;
			for (MethodNode mn : cn.methods) {
				if ("<clinit>".equals(mn.name) && "()V".equals(mn.desc)) {
					clinit = mn;
					break;
				}
			}
			if (clinit == null || clinit.instructions == null || clinit.instructions.size() == 0) {
				continue;
			}

			ExecutionResult clinitRes = vm.execute(cn, clinit, List.of());
			if (clinitRes.truncatedByBudget()) {
				continue;
			}
			for (FieldNode fn : cn.fields) {
				if ((fn.access & Opcodes.ACC_STATIC) == 0) {
					continue;
				}
				FieldKey key = new FieldKey(cn.name, fn.name, fn.desc);
				if (mutatedStaticFields.contains(key)) {
					continue;
				}
				ColdValue val = clinitRes.finalHeap().getStaticField(key);
				Object javaVal = extractConstant(val, clinitRes);
				if (javaVal != null) {
					constants.put(key, javaVal);
				}
			}
		}
		return constants;
	}

	@Nullable
	private static Object extractConstant(@Nonnull ColdValue val, @Nonnull ExecutionResult res) {
		if (val instanceof ColdValue.ConcreteInt ci) {
			return ci.value();
		}
		if (val instanceof ColdValue.ConcreteLong cl) {
			return cl.value();
		}
		if (val instanceof ColdValue.ConcreteFloat cf) {
			return cf.value();
		}
		if (val instanceof ColdValue.ConcreteDouble cd) {
			return cd.value();
		}
		if (val instanceof ColdValue.ObjectRef ref
				&& res.finalHeap().getObject(ref.heapId()) instanceof HeapObject.HeapString hs) {
			return hs.value();
		}
		return null;
	}

	private static boolean isSupportedConstantValue(@Nonnull Object val) {
		return val instanceof Integer || val instanceof Long || val instanceof Float
				|| val instanceof Double || val instanceof String;
	}

	private static boolean isOpenWorldRoot(
			@Nonnull ClassNode cn,
			@Nonnull MethodNode mn,
			boolean classHasDeclaredReflection,
			boolean anyDeclaredReflection
	) {
		if (classHasDeclaredReflection) {
			return true;
		}
		if ((mn.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)) != 0) {
			return true;
		}
		if ("<init>".equals(mn.name) || "<clinit>".equals(mn.name) || "main".equals(mn.name)) {
			return true;
		}
		if ((mn.access & Opcodes.ACC_PRIVATE) != 0) {
			return false;
		}
		// Package-private static methods can be specialized/pruned when no class uses declared reflection
		if ((mn.access & Opcodes.ACC_STATIC) != 0 && !anyDeclaredReflection) {
			return false;
		}
		return true;
	}

	private static boolean isAnalyzable(@Nonnull MethodNode mn) {
		return (mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
				&& !"<clinit>".equals(mn.name)
				&& mn.instructions != null
				&& mn.instructions.size() > 0
				&& mn.instructions.size() <= MAX_METHOD_INSNS;
	}
}
