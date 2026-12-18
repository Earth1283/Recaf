package software.coley.recaf.services.decompile;

import jakarta.annotation.Nonnull;
import org.jboss.weld.util.LazyValueHolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import software.coley.recaf.RecafConstants;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.deobfuscation.transform.generic.ControlFlowCleanupTransformer;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.workspace.model.Workspace;

import java.util.BitSet;
import java.util.function.Function;

/** Prepares a temporary class for the interactive decompiler's simplified flow view. */
final class DecompilerFlowSimplifier {
	private static final Logger logger = Logging.get(DecompilerFlowSimplifier.class);
	private static final int MAX_CLASS_BYTES = 2_000_000;
	private final Function<Workspace, InheritanceGraph> graphProvider;
	private final ControlFlowCleanupTransformer cleanup = new ControlFlowCleanupTransformer();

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
			BitSet changedMethods = cleanup.simplify(node, name -> {
				var info = workspace.getPrimaryResource().getJvmClassBundle().get(name);
				if (info == null || info.getBytecode().length > MAX_CLASS_BYTES) return null;
				var decoder = new ClassNode();
				info.getClassReader().accept(decoder, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
				return decoder;
			});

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
