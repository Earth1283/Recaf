package software.coley.recaf.services.decompile.filter;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.decompile.DecompilerManagerConfig;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.util.bytecode.TryCatchRepairUtil;
import software.coley.recaf.util.visitors.WorkspaceClassWriter;
import software.coley.recaf.workspace.model.Workspace;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Repairs obfuscated try-catch blocks, debug ranges and excessive local spills on a decompiler-only copy.
 */
public class DecompilerBytecodeRepairFilter implements JvmBytecodeFilter {
	private static final Logger logger = Logging.get(DecompilerBytecodeRepairFilter.class);
	private final Supplier<DecompilerManagerConfig> configSupplier;
	private final Function<Workspace, InheritanceGraph> graphProvider;

	/**
	 * @param config
	 * 		Decompiler manager config controlling repair toggles.
	 */
	public DecompilerBytecodeRepairFilter(@Nonnull DecompilerManagerConfig config) {
		this(() -> config);
	}

	/**
	 * @param configSupplier
	 * 		Supplier providing the active decompiler manager config controlling repair toggles.
	 */
	public DecompilerBytecodeRepairFilter(@Nonnull Supplier<DecompilerManagerConfig> configSupplier) {
		this(configSupplier, workspace -> new InheritanceGraph(workspace, false));
	}

	public DecompilerBytecodeRepairFilter(@Nonnull Supplier<DecompilerManagerConfig> configSupplier,
	                                     @Nonnull Function<Workspace, InheritanceGraph> graphProvider) {
		this.configSupplier = configSupplier;
		this.graphProvider = graphProvider;
	}

	@Nonnull
	@Override
	public byte[] filter(@Nonnull Workspace workspace, @Nonnull JvmClassInfo initialClassInfo, @Nonnull byte[] bytecode) {
		DecompilerManagerConfig config = configSupplier.get();
		boolean repairSpills = config.getFilterRepairSpills().getValue() && bytecode.length <= 2_000_000;
		return repair(workspace, initialClassInfo, bytecode, config, repairSpills);
	}

	private byte[] repair(Workspace workspace, JvmClassInfo initialClassInfo, byte[] bytecode,
	                      DecompilerManagerConfig config, boolean repairSpills) {
		boolean repairTryCatch = config.getFilterRepairTryCatch().getValue();
		boolean repairDebugRanges = config.getFilterRepairDebugRanges().getValue();
		if (!repairTryCatch && !repairDebugRanges && !repairSpills)
			return bytecode;

		try {
			ClassNode node = new ClassNode();
			new ClassReader(bytecode).accept(node, 0);

			boolean modified = false;
			if (repairTryCatch) {
				modified = CheckedExceptionRethrow.preserve(workspace, node);
				modified |= TryCatchRepairUtil.repairTryCatches(node);
			}
			if (repairDebugRanges)
				modified |= TryCatchRepairUtil.repairLocalVariables(node);

			boolean spills = repairSpills && new LocalSpillRepair().repair(node);
			if (!modified && !spills)
				return bytecode;

			ClassWriter writer = spills ? new WorkspaceClassWriter(graphProvider.apply(workspace), ClassWriter.COMPUTE_FRAMES) :
					new ClassWriter(0);
			node.accept(writer);
			return writer.toByteArray();
		} catch (Throwable t) {
			// An unverifiable rewrite or a frame computation failure must not cost the
			// reader the other repairs. Retry those on fresh, untouched input.
			if (repairSpills && t instanceof Exception && !Thread.currentThread().isInterrupted()) {
				logger.debug("Skipping spill repair for '{}': {}", initialClassInfo.getName(), t.getMessage());
				return repair(workspace, initialClassInfo, bytecode, config, false);
			}
			logger.debug("Skipping pre-decompile bytecode repair for '{}': {}", initialClassInfo.getName(), t.getMessage());
			return bytecode;
		}
	}
}
