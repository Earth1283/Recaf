package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.analysis.DeadBranchEliminationPass;
import software.coley.coldspot.analysis.StackCleanupPass;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;

import java.util.Collection;
import java.util.Set;

/**
 * High-level orchestrator that applies whole-program constant squashing,
 * IPCP branch elimination, and optional dead method/field removal.
 */
public final class WholeProgramSimplifier {
	public static final int DEFAULT_MAX_ITERATIONS = 4;

	public record WholeProgramStats(
			int staticFieldsFolded,
			int callsFolded,
			int branchesAndInsnsPruned,
			int deadMethodsRemoved,
			int deadFieldsRemoved
	) {
	}

	@Nonnull
	public WholeProgramStats simplify(
			@Nonnull Collection<ClassNode> programClasses,
			@Nonnull ClassResolver resolver,
			@Nonnull ColdConfig config,
			@Nullable Set<MethodKey> explicitRoots,
			boolean removeDeadMembers
	) {
		return simplify(programClasses, resolver, config, explicitRoots, removeDeadMembers, DEFAULT_MAX_ITERATIONS);
	}

	@Nonnull
	public WholeProgramStats simplify(
			@Nonnull Collection<ClassNode> programClasses,
			@Nonnull ClassResolver resolver,
			@Nonnull ColdConfig config,
			@Nullable Set<MethodKey> explicitRoots,
			boolean removeDeadMembers,
			int maxIterations
	) {
		int iterations = Math.max(1, maxIterations);
		WholeProgramAnalyzer analyzer = new WholeProgramAnalyzer(resolver, config, Math.max(WholeProgramAnalyzer.DEFAULT_MAX_IPCP_WAVES, iterations * 2));
		ColdSpotVm vm = new ColdSpotVm(resolver, config);
		ConstantFoldingPass foldingPass = new ConstantFoldingPass();
		DeadBranchEliminationPass dcePass = new DeadBranchEliminationPass();
		StackCleanupPass cleanupPass = new StackCleanupPass();

		int staticFieldsFolded = 0;
		int callsFolded = 0;
		int branchesAndInsnsPruned = 0;
		WholeProgramResult finalAnalysis = null;

		for (int iter = 0; iter < iterations; iter++) {
			WholeProgramResult current = analyzer.analyze(programClasses, explicitRoots);
			int iterChanges = 0;
			boolean handlersChanged = false;

			for (ClassNode cn : programClasses) {
				for (MethodNode mn : cn.methods) {
					if ((mn.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
							|| "<clinit>".equals(mn.name)
							|| mn.instructions == null
							|| mn.instructions.size() == 0) {
						continue;
					}
					MethodKey key = new MethodKey(cn.name, mn.name, mn.desc);
					ObservedCallArgs specArgs = current.specializedArguments().get(key);
					int sf = foldingPass.foldStaticFields(cn, mn, current.constantStaticFields());
					staticFieldsFolded += sf;
					iterChanges += sf;

					ExecutionResult res = current.methodResults().get(key);
					if (sf > 0 || res == null) {
						res = vm.analyzeMethod(cn, mn, specArgs, current.constantStaticFields());
					}
					if (res.truncatedByBudget()) {
						continue;
					}
					int cf = foldingPass.fold(cn, mn, res);
					callsFolded += cf;
					iterChanges += cf;
					if (cf > 0) {
						cleanupPass.cleanup(mn);
						res = vm.analyzeMethod(cn, mn, specArgs, current.constantStaticFields());
						if (res.truncatedByBudget()) {
							continue;
						}
					}
					int handlersBefore = mn.tryCatchBlocks.size();
					int dce = dcePass.eliminate(cn, mn, res);
					handlersChanged |= handlersBefore != mn.tryCatchBlocks.size();
					branchesAndInsnsPruned += dce;
					iterChanges += dce;
					if (dce > 0) {
						cleanupPass.cleanup(mn);
					}
				}
			}

			if (iterChanges == 0) {
				// Exception handler removals are excluded from the instruction change count.
				if (!handlersChanged) {
					finalAnalysis = current;
				}
				break;
			}
		}

		int deadMethodsRemoved = 0;
		int deadFieldsRemoved = 0;
		if (removeDeadMembers) {
			WholeProgramResult post = finalAnalysis == null ? analyzer.analyze(programClasses, explicitRoots) : finalAnalysis;
			for (ClassNode cn : programClasses) {
				int beforeMethods = cn.methods.size();
				cn.methods.removeIf(mn -> post.deadMethods().contains(new MethodKey(cn.name, mn.name, mn.desc)));
				deadMethodsRemoved += (beforeMethods - cn.methods.size());

				int beforeFields = cn.fields.size();
				cn.fields.removeIf(fn -> post.deadStaticFields().contains(new FieldKey(cn.name, fn.name, fn.desc)));
				deadFieldsRemoved += (beforeFields - cn.fields.size());
			}
		}

		return new WholeProgramStats(
				staticFieldsFolded,
				callsFolded,
				branchesAndInsnsPruned,
				deadMethodsRemoved,
				deadFieldsRemoved
		);
	}
}
