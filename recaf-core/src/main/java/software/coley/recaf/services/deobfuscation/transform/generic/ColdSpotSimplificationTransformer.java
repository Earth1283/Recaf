package software.coley.recaf.services.deobfuscation.transform.generic;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.Dependent;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.analysis.DeadBranchEliminationPass;
import software.coley.coldspot.analysis.DiscardedExpressionPass;
import software.coley.coldspot.analysis.StackCleanupPass;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.program.MethodKey;
import software.coley.coldspot.program.ObservedCallArgs;
import software.coley.coldspot.program.WholeProgramAnalyzer;
import software.coley.coldspot.program.WholeProgramResult;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.transform.ClassTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformerContext;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.services.transform.TransformationParameter;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A transformer backed by the ColdSpot abstract/partial-evaluating JVM interpreter.
 * <p>
 * Folds pure interprocedural constant calls (including string decryptors) and eliminates
 * proven-dead conditional branches and unreachable switch arms using path-sensitive
 * known-bits, interval, and non-nullness domains.
 */
@Dependent
public class ColdSpotSimplificationTransformer implements JvmClassTransformer {
	public static final String IDENTIFIER = "peephole.flow.coldspot";
	public static final String KEY_MAX_STEPS = IDENTIFIER + ".max-steps";
	public static final String KEY_MAX_CALL_DEPTH = IDENTIFIER + ".max-call-depth";
	public static final String KEY_MAX_BRANCH_VISITS = IDENTIFIER + ".max-branch-visits";
	public static final String KEY_AUTO_RUN_CLINIT = IDENTIFIER + ".auto-run-clinit";
	public static final String KEY_FOLD_CALLS = IDENTIFIER + ".fold-calls";
	public static final String KEY_ELIMINATE_DEAD_BRANCHES = IDENTIFIER + ".eliminate-dead-branches";
	public static final String KEY_WHOLE_PROGRAM = IDENTIFIER + ".whole-program";
	public static final String KEY_REMOVE_DEAD_METHODS = IDENTIFIER + ".remove-dead-methods";
	public static final String KEY_MAX_ITERATIONS = IDENTIFIER + ".max-iterations";

	private static final int DEFAULT_MAX_STEPS = 20_000;
	private static final int DEFAULT_MAX_CALL_DEPTH = 16;
	private static final int DEFAULT_MAX_BRANCH_VISITS = 64;
	private static final boolean DEFAULT_AUTO_RUN_CLINIT = true;
	private static final boolean DEFAULT_FOLD_CALLS = true;
	private static final boolean DEFAULT_ELIMINATE_DEAD_BRANCHES = true;
	private static final boolean DEFAULT_WHOLE_PROGRAM = true;
	private static final boolean DEFAULT_REMOVE_DEAD_METHODS = false;
	private static final int DEFAULT_MAX_ITERATIONS = 4;
	private static final int MAX_WHOLE_PROGRAM_CLASSES = 2_000;
	private static final int MAX_METHOD_INSNS = 4_000;

	private static final TransformationParameter<Integer> MAX_STEPS_PARAMETER =
			new TransformationParameter<>(KEY_MAX_STEPS, int.class, DEFAULT_MAX_STEPS);
	private static final TransformationParameter<Integer> MAX_CALL_DEPTH_PARAMETER =
			new TransformationParameter<>(KEY_MAX_CALL_DEPTH, int.class, DEFAULT_MAX_CALL_DEPTH);
	private static final TransformationParameter<Integer> MAX_BRANCH_VISITS_PARAMETER =
			new TransformationParameter<>(KEY_MAX_BRANCH_VISITS, int.class, DEFAULT_MAX_BRANCH_VISITS);
	private static final TransformationParameter<Boolean> AUTO_RUN_CLINIT_PARAMETER =
			new TransformationParameter<>(KEY_AUTO_RUN_CLINIT, boolean.class, DEFAULT_AUTO_RUN_CLINIT);
	private static final TransformationParameter<Boolean> FOLD_CALLS_PARAMETER =
			new TransformationParameter<>(KEY_FOLD_CALLS, boolean.class, DEFAULT_FOLD_CALLS);
	private static final TransformationParameter<Boolean> ELIMINATE_DEAD_BRANCHES_PARAMETER =
			new TransformationParameter<>(KEY_ELIMINATE_DEAD_BRANCHES, boolean.class, DEFAULT_ELIMINATE_DEAD_BRANCHES);
	private static final TransformationParameter<Boolean> WHOLE_PROGRAM_PARAMETER =
			new TransformationParameter<>(KEY_WHOLE_PROGRAM, boolean.class, DEFAULT_WHOLE_PROGRAM);
	private static final TransformationParameter<Boolean> REMOVE_DEAD_METHODS_PARAMETER =
			new TransformationParameter<>(KEY_REMOVE_DEAD_METHODS, boolean.class, DEFAULT_REMOVE_DEAD_METHODS);
	private static final TransformationParameter<Integer> MAX_ITERATIONS_PARAMETER =
			new TransformationParameter<>(KEY_MAX_ITERATIONS, int.class, DEFAULT_MAX_ITERATIONS);

	@Nullable
	private volatile WholeProgramResult wholeProgramResult;

	@Override
	public void setup(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace) throws TransformationException {
		wholeProgramResult = null;
		if (!context.getParameters().getBoolean(KEY_WHOLE_PROGRAM, DEFAULT_WHOLE_PROGRAM)) {
			return;
		}
		if (!context.getParameters().getBoolean(KEY_FOLD_CALLS, DEFAULT_FOLD_CALLS)
				&& !context.getParameters().getBoolean(KEY_ELIMINATE_DEAD_BRANCHES, DEFAULT_ELIMINATE_DEAD_BRANCHES)
				&& !context.getParameters().getBoolean(KEY_REMOVE_DEAD_METHODS, DEFAULT_REMOVE_DEAD_METHODS)) {
			return;
		}
		JvmClassBundle primaryBundle = workspace.getPrimaryResource().getJvmClassBundle();
		if (primaryBundle.size() == 0 || primaryBundle.size() > MAX_WHOLE_PROGRAM_CLASSES) {
			return;
		}
		Map<String, ClassNode> programNodes = new HashMap<>(primaryBundle.size() * 2);
		for (JvmClassInfo classInfo : primaryBundle.values()) {
			if (context.isCancellationRequested()) {
				return;
			}
			ClassNode cn = context.getNode(primaryBundle, classInfo);
			programNodes.put(cn.name, cn);
		}
		ColdConfig config = buildConfig(context);
		int maxIterations = Math.max(1, context.getParameters().getInt(KEY_MAX_ITERATIONS, DEFAULT_MAX_ITERATIONS));
		ClassResolver resolver = new WholeProgramClassResolver(context, programNodes);
		WholeProgramAnalyzer analyzer = new WholeProgramAnalyzer(
				resolver, config, Math.max(WholeProgramAnalyzer.DEFAULT_MAX_IPCP_WAVES, maxIterations * 2));
		wholeProgramResult = analyzer.analyzeSummary(programNodes.values(), context::isCancellationRequested);
	}

	@Override
	public void transform(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace,
	                      @Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle bundle,
	                      @Nonnull JvmClassInfo initialClassState) throws TransformationException {
		ClassNode node = context.getNode(bundle, initialClassState);
		ColdConfig config = buildConfig(context);
		boolean foldCalls = context.getParameters().getBoolean(KEY_FOLD_CALLS, DEFAULT_FOLD_CALLS);
		boolean eliminateDeadBranches = context.getParameters().getBoolean(KEY_ELIMINATE_DEAD_BRANCHES, DEFAULT_ELIMINATE_DEAD_BRANCHES);
		boolean removeDeadMethods = context.getParameters().getBoolean(KEY_REMOVE_DEAD_METHODS, DEFAULT_REMOVE_DEAD_METHODS);
		int maxIterations = Math.max(1, context.getParameters().getInt(KEY_MAX_ITERATIONS, DEFAULT_MAX_ITERATIONS));
		if (!foldCalls && !eliminateDeadBranches && !removeDeadMethods) {
			return;
		}

		WholeProgramResult wp = wholeProgramResult;
		Map<FieldKey, Object> constantStaticFields = wp != null ? wp.constantStaticFields() : Collections.emptyMap();

		ClassResolver resolver = new ContextClassResolver(context, node);
		ColdSpotVm vm = new ColdSpotVm(resolver, config);
		ConstantFoldingPass foldingPass = new ConstantFoldingPass();
		DeadBranchEliminationPass dcePass = new DeadBranchEliminationPass();
		StackCleanupPass cleanupPass = new StackCleanupPass();

		boolean dirty = false;
		if (foldCalls || eliminateDeadBranches) {
			for (MethodNode method : node.methods) {
				if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
						|| "<clinit>".equals(method.name)
						|| method.instructions == null
						|| method.instructions.size() == 0) {
					continue;
				}

				if (eliminateDeadBranches)
					dirty |= DiscardedExpressionPass.remove(method) > 0;
				if (method.instructions.size() > MAX_METHOD_INSNS)
					continue;

				ObservedCallArgs specArgs = wp != null
						? wp.specializedArguments().get(new MethodKey(node.name, method.name, method.desc))
						: null;

				for (int round = 0; round < maxIterations; round++) {
					if (round == 0 && foldCalls && !constantStaticFields.isEmpty()) {
						int staticFolded = foldingPass.foldStaticFields(node, method, constantStaticFields);
						if (staticFolded > 0) {
							dirty = true;
						}
					}
					ExecutionResult result = vm.analyzeMethod(node, method, specArgs, constantStaticFields);
					if (result.truncatedByBudget()) {
						break;
					}
					boolean roundChanged = false;
					if (foldCalls) {
						int folded = foldingPass.fold(node, method, result, call -> {
							// Virtual dispatch can select a different implementation from the declared owner.
							if (call.getOpcode() == Opcodes.INVOKESTATIC)
								context.recordInlinedMethod(call.owner, call.name, call.desc);
						});
						if (folded > 0) {
							cleanupPass.cleanup(method);
							dirty = true;
							roundChanged = true;
							if (eliminateDeadBranches) {
								result = vm.analyzeMethod(node, method, specArgs, constantStaticFields);
								if (result.truncatedByBudget()) {
									break;
								}
							}
						}
					}
					if (eliminateDeadBranches) {
						int pruned = dcePass.eliminate(node, method, result);
						if (pruned > 0) {
							cleanupPass.cleanup(method);
							dirty = true;
							roundChanged = true;
						}
					}
					if (!roundChanged) {
						break;
					}
				}
			}
		}

		if (removeDeadMethods && wp != null && !wp.deadMethods().isEmpty()) {
			int before = node.methods.size();
			node.methods.removeIf(mn -> wp.deadMethods().contains(new MethodKey(node.name, mn.name, mn.desc)));
			if (node.methods.size() != before) {
				dirty = true;
			}
		}

		if (dirty) {
			context.setRecomputeFrames(initialClassState.getName());
			context.setNode(bundle, initialClassState, node);
		}
	}

	@Nonnull
	private static ColdConfig buildConfig(@Nonnull JvmTransformerContext context) {
		return new ColdConfig(
				context.getParameters().getInt(KEY_MAX_STEPS, DEFAULT_MAX_STEPS),
				context.getParameters().getInt(KEY_MAX_CALL_DEPTH, DEFAULT_MAX_CALL_DEPTH),
				context.getParameters().getInt(KEY_MAX_BRANCH_VISITS, DEFAULT_MAX_BRANCH_VISITS),
				context.getParameters().getBoolean(KEY_AUTO_RUN_CLINIT, DEFAULT_AUTO_RUN_CLINIT)
		);
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedPredecessors() {
		return Set.of(TryCatchRepairTransformer.class, StaticValueInliningTransformer.class);
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedSuccessors() {
		return Set.of(
				EmptyControlFlowRemovingTransformer.class,
				DeadCodeRemovingTransformer.class,
				GotoInliningTransformer.class,
				VariableFoldingTransformer.class
		);
	}

	@Nonnull
	@Override
	public String identifier() {
		return IDENTIFIER;
	}

	@Nonnull
	@Override
	public String beforeExample() {
		return """
				if (((x * 2) & 1) != 0) {
				    return decrypt("dead");
				}
				return decrypt("live");
				""";
	}

	@Nonnull
	@Override
	public String afterExample() {
		return """
				return "decoded";
				""";
	}

	@Nonnull
	@Override
	public List<TransformationParameter<?>> getParameterDefinitions() {
		return List.of(
				MAX_STEPS_PARAMETER,
				MAX_CALL_DEPTH_PARAMETER,
				MAX_BRANCH_VISITS_PARAMETER,
				AUTO_RUN_CLINIT_PARAMETER,
				FOLD_CALLS_PARAMETER,
				ELIMINATE_DEAD_BRANCHES_PARAMETER,
				WHOLE_PROGRAM_PARAMETER,
				REMOVE_DEAD_METHODS_PARAMETER,
				MAX_ITERATIONS_PARAMETER
		);
	}

	private static final class WholeProgramClassResolver implements ClassResolver {
		private final JvmTransformerContext context;
		private final Map<String, ClassNode> programNodes;
		private final Map<String, Optional<ClassNode>> cache = new ConcurrentHashMap<>();

		private WholeProgramClassResolver(@Nonnull JvmTransformerContext context, @Nonnull Map<String, ClassNode> programNodes) {
			this.context = context;
			this.programNodes = programNodes;
		}

		@Nullable
		@Override
		public ClassNode resolve(@Nonnull String internalName) {
			ClassNode direct = programNodes.get(internalName);
			if (direct != null) {
				return direct;
			}
			if (internalName.startsWith("java/")
					|| internalName.startsWith("javax/")
					|| internalName.startsWith("sun/")
					|| internalName.startsWith("jdk/")) {
				return null;
			}
			return cache.computeIfAbsent(internalName, name -> Optional.ofNullable(context.resolveClassNode(name)))
					.orElse(null);
		}
	}

	private static final class ContextClassResolver implements ClassResolver {
		private final JvmTransformerContext context;
		private final ClassNode currentNode;
		private final Map<String, Optional<ClassNode>> cache = new HashMap<>();

		private ContextClassResolver(@Nonnull JvmTransformerContext context, @Nonnull ClassNode currentNode) {
			this.context = context;
			this.currentNode = currentNode;
		}

		@Nullable
		@Override
		public ClassNode resolve(@Nonnull String internalName) {
			if (internalName.equals(currentNode.name)) {
				return currentNode;
			}
			if (internalName.startsWith("java/")
					|| internalName.startsWith("javax/")
					|| internalName.startsWith("sun/")
					|| internalName.startsWith("jdk/")) {
				return null;
			}
			return cache.computeIfAbsent(internalName, name -> Optional.ofNullable(context.resolveClassNode(name)))
					.orElse(null);
		}
	}
}
