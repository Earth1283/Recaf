package software.coley.recaf.services.deobfuscation.transform.generic;

import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.Dependent;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.DiscardedExpressionPass;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformerContext;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.analysis.ReInterpreter;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.BitSet;
import java.util.function.Supplier;

/** Shared bounded cleanup for the editor preview and the obfuscated plugin preset. */
@Dependent
public class ControlFlowCleanupTransformer implements JvmClassTransformer {
	public static final String IDENTIFIER = "peephole.flow.cleanup";
	private static final int MAX_METHOD_INSTRUCTIONS = 16_000;
	private static final long MAX_METHOD_FRAME_SLOTS = 1_000_000;
	private static final long CLASS_FRAME_SLOT_BUDGET = 12_000_000;
	private static final int MAX_ROUNDS = 3;
	private final DeadCodeRemovingTransformer deadCode = new DeadCodeRemovingTransformer();

	@Override
	@Nonnull
	public String identifier() {
		return IDENTIFIER;
	}

	@Override
	public void transform(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace,
	                      @Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle bundle,
	                      @Nonnull JvmClassInfo initialClassState) throws TransformationException {
		ClassNode node = context.getNode(bundle, initialClassState);
		BitSet changed = simplify(node, name -> {
			var info = bundle.get(name);
			return info == null ? null : context.getNode(bundle, info);
		});
		if (!changed.isEmpty()) {
			context.setRecomputeFrames(initialClassState.getName());
			context.setNode(bundle, initialClassState, node);
		}
	}

	/** @return Indices of methods changed in the supplied class. */
	@Nonnull
	public BitSet simplify(@Nonnull ClassNode node, @Nonnull ClassResolver resolver) throws TransformationException {
		Supplier<ReInterpreter> interpreter = () -> new ReInterpreter(null);
		BitSet changedMethods = new BitSet();
		var rethrows = new TransparentRethrowPass(node);
		var stringSwitches = new StringSwitchPass(resolver, node);
		long remaining = CLASS_FRAME_SLOT_BUDGET;

		for (int i = 0; i < node.methods.size(); i++) {
			if (Thread.currentThread().isInterrupted())
				return new BitSet();
			MethodNode method = node.methods.get(i);
			int size = method.instructions.size();
			if (size == 0 || AsmInsnUtil.hasLegacySubroutine(method))
				continue;
			// Shrink padding before charging the dataflow budget, even in very large methods.
			if (DiscardedExpressionPass.remove(method) > 0)
				changedMethods.set(i);
			if (method.instructions.size() > MAX_METHOD_INSTRUCTIONS)
				continue;
			if (rethrows.remove(method)) {
				deadCode.prune(node, method);
				changedMethods.set(i);
			}
			for (int round = 0; round < MAX_ROUNDS && !Thread.currentThread().isInterrupted(); round++) {
				long slots = method.instructions.size() * (1L + method.maxLocals + method.maxStack);
				if (slots > MAX_METHOD_FRAME_SLOTS || slots > remaining)
					break;
				remaining -= slots;
				boolean changed = DispatcherInliningTransformer.inlineDispatchers(node.name, method, interpreter);
				// Remove obsolete dispatcher edges before the next dataflow analysis.
				if (changed)
					deadCode.prune(node, method);
				boolean folded = OpaquePredicateFoldingTransformer.foldPredicates(node, method);
				boolean discarded = DiscardedExpressionPass.remove(method) > 0;
				boolean threaded = EmptyControlFlowRemovingTransformer.simplify(method);
				if (!changed && !folded && !discarded && !threaded)
					break;
				if (folded || threaded)
					deadCode.prune(node, method);
				changedMethods.set(i);
			}
			if (stringSwitches.simplify(method))
				changedMethods.set(i);
		}
		return changedMethods;
	}
}
