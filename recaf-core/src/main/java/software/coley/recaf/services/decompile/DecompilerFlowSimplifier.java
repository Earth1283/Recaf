package software.coley.recaf.services.decompile;

import jakarta.annotation.Nonnull;
import org.jboss.weld.util.LazyValueHolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import software.coley.recaf.RecafConstants;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.deobfuscation.transform.generic.DeadCodeRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.DispatcherInliningTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.EmptyControlFlowRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.OpaquePredicateFoldingTransformer;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.analysis.ReInterpreter;
import software.coley.recaf.workspace.model.Workspace;

import java.util.BitSet;
import java.util.function.Function;
import java.util.function.Supplier;

/** Prepares a temporary class for the interactive decompiler's simplified flow view. */
final class DecompilerFlowSimplifier {
	private static final Logger logger = Logging.get(DecompilerFlowSimplifier.class);
	private static final int MAX_CLASS_BYTES = 2_000_000;
	private static final int MAX_METHOD_INSTRUCTIONS = 16_000;
	private static final long MAX_METHOD_FRAME_SLOTS = 1_000_000;
	private static final long CLASS_FRAME_SLOT_BUDGET = 12_000_000;
	private static final int MAX_ROUNDS = 3;
	private final Function<Workspace, InheritanceGraph> graphProvider;
	private final DeadCodeRemovingTransformer deadCode = new DeadCodeRemovingTransformer();

	DecompilerFlowSimplifier(@Nonnull Function<Workspace, InheritanceGraph> graphProvider) {
		this.graphProvider = graphProvider;
	}

	@Nonnull
	Result simplify(@Nonnull Workspace workspace, @Nonnull JvmClassInfo input) {
		if (input.getBytecode().length > MAX_CLASS_BYTES)
			return new Result(input, 0);
		try {
			ClassReader reader = input.getClassReader();
			ClassNode node = new ClassNode();
			reader.accept(node, ClassReader.SKIP_FRAMES);
			Supplier<ReInterpreter> interpreter = () -> new ReInterpreter(null);
			BitSet changedMethods = new BitSet();
			long remaining = CLASS_FRAME_SLOT_BUDGET;

			for (int i = 0; i < node.methods.size(); i++) {
				if (Thread.currentThread().isInterrupted())
					return new Result(input, 0);
				MethodNode method = node.methods.get(i);
				int size = method.instructions.size();
				if (size == 0 || size > MAX_METHOD_INSTRUCTIONS || AsmInsnUtil.hasLegacySubroutine(method))
					continue;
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
					boolean threaded = EmptyControlFlowRemovingTransformer.simplify(method);
					if (!changed && !folded && !threaded)
						break;
					if (folded || threaded)
						deadCode.prune(node, method);
					changedMethods.set(i);
				}
			}

			if (changedMethods.isEmpty() || Thread.currentThread().isInterrupted())
				return new Result(input, 0);
			byte[] code = writeChangedMethods(workspace, reader, node, changedMethods);
			return new Result(input.toJvmClassBuilder().adaptFrom(code).build(), changedMethods.cardinality());
		} catch (RuntimeException | TransformationException ex) {
			logger.debug("Skipping simplified flow for '{}': {}", input.getName(), ex.getMessage());
			return new Result(input, 0);
		}
	}

	private byte[] writeChangedMethods(Workspace workspace, ClassReader reader, ClassNode node, BitSet changedMethods) {
		LazyValueHolder<InheritanceGraph> graph = LazyValueHolder.forSupplier(() -> graphProvider.apply(workspace));
		ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES) {
			@Override
			protected String getCommonSuperClass(String first, String second) {
				return graph.get().getCommon(first, second);
			}
		};
		reader.accept(new ClassVisitor(RecafConstants.getAsmVersion(), writer) {
			private int methodIndex;

			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
				MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
				int index = methodIndex++;
				if (!changedMethods.get(index))
					return visitor;
				node.methods.get(index).accept(visitor);
				return null;
			}
		}, 0);
		return writer.toByteArray();
	}

	record Result(JvmClassInfo classInfo, int changedMethods) {}
}
