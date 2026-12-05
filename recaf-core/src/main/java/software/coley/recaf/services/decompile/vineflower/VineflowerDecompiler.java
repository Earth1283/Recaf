package software.coley.recaf.services.decompile.vineflower;

import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jetbrains.java.decompiler.main.DecompilerContext;
import org.jetbrains.java.decompiler.main.Fernflower;
import org.jetbrains.java.decompiler.main.decompiler.CancelationManager;
import org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler;
import org.jetbrains.java.decompiler.main.extern.IResultSaver;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.decompile.AbstractJvmDecompiler;
import software.coley.recaf.services.decompile.DecompileResult;
import software.coley.recaf.workspace.model.Workspace;

import java.util.HashMap;
import java.util.function.UnaryOperator;

/**
 * Vineflower decompiler implementation.
 *
 * @author therathatter
 */
@ApplicationScoped
public class VineflowerDecompiler extends AbstractJvmDecompiler {
	public static final String NAME = "Vineflower";
	private static final String CANCELLATION_PROPERTY = "recaf-request-cancellation";
	private final VineflowerConfig config;
	private final IResultSaver dummySaver = new DummyResultSaver();

	static {
		// Vineflower runs reconstruction on its own workers. They share the request through
		// the decompiler context's properties, even when Recaf has stopped waiting for them.
		CancelationManager.setCancelationChecker(() -> {
			if (Thread.currentThread().isInterrupted() || DecompilerContext.getCurrentContext() != null
					&& DecompilerContext.getProperty(CANCELLATION_PROPERTY) instanceof RequestCancellation request
					&& request.isCancelled())
				CancelationManager.cancel();
		});
	}

	/**
	 * New Vineflower decompiler instance.
	 *
	 * @param config
	 * 		Decompiler configuration.
	 */
	@Inject
	public VineflowerDecompiler(@Nonnull VineflowerConfig config) {
		super(NAME, ConsoleDecompiler.version(), config);
		this.config = config;
	}

	@Nonnull
	@Override
	public DecompileResult decompileInternal(@Nonnull Workspace workspace, @Nonnull JvmClassInfo info) {
		if (Thread.currentThread().isInterrupted())
			return new DecompileResult(config.getHash());
		VineflowerLogger logger = new VineflowerLogger(config);
		RequestCancellation request = new RequestCancellation();
		var properties = new HashMap<>(config.getFernflowerProperties());
		properties.put(CANCELLATION_PROPERTY, request);
		Fernflower fernflower = new Fernflower(dummySaver, properties, logger);

		try {
			UnaryOperator<JvmClassInfo> nestedView = nested -> nestedClassView(workspace, info.getName(), nested);
			ClassSource source = new ClassSource(workspace, info, nestedView);
			fernflower.addSource(source);
			fernflower.addLibrary(new LibrarySource(workspace, info, nestedView));
			fernflower.decompileContext();

			String decompiled = source.getSink().getDecompiledOutput().get();
			if (decompiled == null || decompiled.isEmpty())
				return new DecompileResult(new IllegalStateException("Missing decompilation output"), config.getHash())
						.withDiagnostics(logger.getDiagnostics());

			return new DecompileResult(decompiled, config.getHash()).withDiagnostics(logger.getDiagnostics());
		} catch (CancelationManager.CanceledException ex) {
			return new DecompileResult(config.getHash());
		} catch (Exception ex) {
			// Vineflower wraps InterruptedException while waiting for the internal workers.
			if (ex.getCause() instanceof InterruptedException) {
				Thread.currentThread().interrupt();
				return new DecompileResult(config.getHash());
			}
			return new DecompileResult(ex, config.getHash()).withDiagnostics(logger.getDiagnostics());
		} finally {
			request.finished = true;
			fernflower.clearContext();
		}
	}

	private static final class RequestCancellation {
		private final Thread owner = Thread.currentThread();
		private volatile boolean finished;

		private boolean isCancelled() {
			return finished || owner.isInterrupted();
		}
	}
}
