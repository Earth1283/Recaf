package software.coley.recaf.services.decompile;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.decompile.filter.JvmBytecodeFilter;
import software.coley.recaf.workspace.model.Workspace;

import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/**
 * Tries CFR, Vineflower, and then Procyon for complete Java source.
 */
public final class AutomaticJvmDecompiler extends AbstractJvmDecompiler {
	public static final String NAME = "Automatic";
	private final JvmDecompiler cfr;
	private final JvmDecompiler vineflower;
	private final JvmDecompiler procyon;

	AutomaticJvmDecompiler(@Nonnull JvmDecompiler cfr, @Nonnull JvmDecompiler vineflower,
	                        @Nullable JvmDecompiler procyon) {
		super(NAME, cfr.getName() + " " + cfr.getVersion() + " / " + vineflower.getName() + " " + vineflower.getVersion()
						+ (procyon == null ? "" : " / " + procyon.getName() + " " + procyon.getVersion()),
				new BaseDecompilerConfig("decompiler-automatic" + DecompilerConfig.CONFIG_SUFFIX) {
					@Override
					public int getHash() {
						int hash = 31 * cfr.getConfig().getHash() + vineflower.getConfig().getHash();
						return procyon == null ? hash : 31 * hash + procyon.getConfig().getHash();
					}
				});
		this.cfr = cfr;
		this.vineflower = vineflower;
		this.procyon = procyon;
	}

	@Override
	public boolean addNestedClassFilter(@Nonnull JvmBytecodeFilter filter) {
		// The manager registers shared nested-class filters with each backend that actually loads classes.
		return false;
	}

	@Nonnull
	@Override
	protected DecompileResult decompileInternal(@Nonnull Workspace workspace, @Nonnull JvmClassInfo classInfo) {
		int configHash = getConfig().getHash();
		if (Thread.currentThread().isInterrupted())
			return new DecompileResult(configHash);

		DecompileResult initial = attempt(cfr, configHash, () -> cfr.decompile(workspace, classInfo));
		if (stopAfter(initial) || isComplete(initial))
			return initial;
		boolean hasPrimarySource = initial.getType() == DecompileResult.ResultType.SUCCESS;
		if (hasPrimarySource && !DecompilationRetryBudget.allowsRetry(classInfo))
			return initial;

		DecompileResult alternative = attempt(vineflower, configHash, () -> vineflower.decompile(workspace, classInfo));
		if (stopAfter(alternative))
			return initial;
		if (isComplete(alternative))
			return alternative;
		boolean useVineflowerPartial = !hasPrimarySource && alternative.getType() == DecompileResult.ResultType.SUCCESS;
		DecompileResult best = useVineflowerPartial ? alternative : initial;

		if (procyon != null && (!useVineflowerPartial || DecompilationRetryBudget.allowsRetry(classInfo))) {
			DecompileResult lastResort = attempt(procyon, configHash, () -> procyon.decompileJava(workspace, classInfo));
			if (!stopAfter(lastResort) && lastResort.getType() == DecompileResult.ResultType.SUCCESS
					&& (best.getType() != DecompileResult.ResultType.SUCCESS || isComplete(lastResort)))
				return lastResort;
		}
		return best;
	}

	private static boolean stopAfter(@Nonnull DecompileResult result) {
		return result.getType() == DecompileResult.ResultType.SKIPPED || Thread.currentThread().isInterrupted();
	}

	private static boolean isComplete(@Nonnull DecompileResult result) {
		return result.getType() == DecompileResult.ResultType.SUCCESS && result.getDiagnostics().isEmpty();
	}

	@Nonnull
	private static DecompileResult attempt(@Nonnull JvmDecompiler decompiler, int configHash,
	                                      @Nonnull Supplier<DecompileResult> operation) {
		if (Thread.currentThread().isInterrupted())
			return new DecompileResult(configHash);
		DecompileResult result;
		try {
			result = operation.get();
			String text = result.getText();
			if (result.getType() == DecompileResult.ResultType.SUCCESS && (text == null || text.isBlank()))
				result = new DecompileResult(new IllegalStateException("No source returned"), configHash);
		} catch (CancellationException ex) {
			result = new DecompileResult(configHash);
		} catch (RuntimeException ex) {
			result = new DecompileResult(ex, configHash);
		}
		return result.withDecompilerName(decompiler.getName()).withConfigHash(configHash);
	}
}
