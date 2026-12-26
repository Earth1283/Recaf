package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.program.MethodKey;
import software.coley.coldspot.program.WholeProgramResult;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.LocalFlowAnalysis;

import java.util.Map;
import java.util.function.Consumer;

/** Shared method pipeline for standalone JARs and Recaf's workspace transformer. */
public final class MethodSimplifier {
	private final ConstantFoldingPass folding = new ConstantFoldingPass();
	private final DeadBranchEliminationPass branches = new DeadBranchEliminationPass();
	private final DeadLocalEliminationPass locals = new DeadLocalEliminationPass();
	private final StackCleanupPass cleanup = new StackCleanupPass();
	private final ColdSpotVm vm;
	private final WholeProgramResult program;
	private final Map<FieldKey, Object> constants;
	private final ColdHeap seed;

	public MethodSimplifier(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config, @Nullable WholeProgramResult program) {
		this(resolver, config, program, ColdHeap.withStaticConstants(program == null ? Map.of() : program.constantStaticFields()));
	}

	/** The seed may be shared by multiple transformers. Each analysis works on its own copy. */
	public MethodSimplifier(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config, @Nullable WholeProgramResult program,
	                        @Nonnull ColdHeap seed) {
		this.vm = ColdSpotVm.forOptimization(resolver, config);
		this.program = program;
		this.constants = program == null ? Map.of() : program.constantStaticFields();
		this.seed = seed;
	}

	public record Changes(int fields, int calls, int computations, int pruned, boolean usedFallback) {
		public boolean changed() {
			return fields + calls + computations + pruned > 0;
		}
	}

	@Nonnull
	public Changes simplify(@Nonnull ClassNode owner, @Nonnull MethodNode method, boolean foldCalls, boolean eliminate,
	                        int maxIterations, @Nonnull Consumer<MethodInsnNode> onFold) {
		if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0 ||
				method.instructions == null || method.instructions.size() == 0 || (!foldCalls && !eliminate))
			return new Changes(0, 0, 0, 0, false);
		MethodKey key = new MethodKey(owner.name, method.name, method.desc);
		boolean initializing = "<clinit>".equals(method.name) || (program != null && program.initializationMethods().contains(key));
		int fields = foldCalls && !initializing ? folding.foldStaticFields(owner, method, constants) : 0;
		int calls = 0, computations = 0, pruned = 0;
		boolean fallback = false;
		for (int iteration = 0; iteration < Math.max(1, maxIterations); iteration++) {
			int before = calls + computations + pruned;
			int handlers = method.tryCatchBlocks.size();
			if (eliminate) pruned += cleanup.cleanup(method);
			boolean interpret = !initializing && needsExecution(method, foldCalls, eliminate);
			ExecutionResult execution = null;
			if (interpret) {
				var args = program == null ? null : program.specializedArguments().get(key);
				execution = vm.analyzeMethodWithHeap(owner, method, args, seed.copy());
				if (execution.truncatedByBudget()) {
					execution = null;
					fallback = true;
				}
			}

			// Establish all proofs against one instruction list. Facts are keyed by node identity
			// during rewrites, so replacing a call cannot shift the evidence for a later branch.
			LocalFlowAnalysis flow = null;
			if (execution == null) flow = LocalFlowAnalysis.analyze(owner.name, method, initializing ? null : vm);
			else if (eliminate) flow = LocalFlowAnalysis.fromExecution(owner.name, method, execution);
			int folded = 0;
			if (foldCalls) folded = execution != null ? folding.fold(owner, method, execution, onFold)
					: folding.fold(method, flow, onFold);
			calls += folded;
			if (eliminate) {
				computations += folding.foldComputations(method, flow);
				pruned += branches.eliminate(method, flow);
				pruned += branches.pruneNonThrowingHandlers(method);
				pruned += locals.eliminate(method);
			}
			if (eliminate || folded != 0) pruned += cleanup.cleanup(method);
			if (method.tryCatchBlocks.size() != handlers) pruned++;
			if (calls + computations + pruned == before) break;
		}
		return new Changes(fields, calls, computations, pruned, fallback);
	}

	private static boolean needsExecution(MethodNode method, boolean foldCalls, boolean eliminate) {
		for (AbstractInsnNode node : method.instructions) {
			if (foldCalls && (node instanceof MethodInsnNode call && !call.name.equals("<init>") ||
					node instanceof InvokeDynamicInsnNode)) return true;
			if (eliminate && (node instanceof JumpInsnNode && node.getOpcode() != Opcodes.GOTO ||
					node.getOpcode() == Opcodes.TABLESWITCH || node.getOpcode() == Opcodes.LOOKUPSWITCH)) return true;
		}
		return false;
	}
}
