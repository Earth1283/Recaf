package software.coley.recaf.services.decompile.cfr;

import jakarta.annotation.Nullable;
import org.benf.cfr.reader.api.OutputSinkFactory;
import org.benf.cfr.reader.api.SinkReturns;
import org.benf.cfr.reader.bytecode.analysis.types.JavaTypeInstance;
import org.benf.cfr.reader.entities.Method;
import org.benf.cfr.reader.util.DecompilerComment;
import org.benf.cfr.reader.util.output.NopSummaryDumper;
import org.benf.cfr.reader.util.output.SummaryDumper;
import org.slf4j.Logger;
import software.coley.recaf.analytics.logging.Logging;
import software.coley.recaf.services.decompile.DecompileDiagnostic;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Cfr logging/output sinker.
 *
 * @author Matt
 */
public class SinkFactoryImpl implements OutputSinkFactory {
	private static final Logger logger = Logging.get(SinkFactoryImpl.class);
	private final List<DecompileDiagnostic> methodDiagnostics = new ArrayList<>();
	private Throwable exception;
	private String decompile;

	SummaryDumper methodSummary() {
		return new NopSummaryDumper() {
			@Override
			public void notifyError(JavaTypeInstance controllingType, Method method, String message) {
				if (!DecompilerComment.UNABLE_TO_STRUCTURE.getSummaryMessage().equals(message)
						&& !message.startsWith("Exception : "))
					return;

				String descriptor = method.getMethodPrototype().getOriginalDescriptor();
				if (descriptor != null) {
					String owner = method.getClassFile().getClassType().getRawName().replace('.', '/');
					var target = new DecompileDiagnostic.Method(owner, method.getName(), descriptor);
					methodDiagnostics.add(new DecompileDiagnostic(target, message, null));
				}
			}
		};
	}

	List<DecompileDiagnostic> getMethodDiagnostics() {
		return methodDiagnostics;
	}

	@Override
	public List<SinkClass> getSupportedSinks(SinkType sinkType, Collection<SinkClass> collection) {
		if (sinkType == SinkType.EXCEPTION && collection.contains(SinkClass.EXCEPTION_MESSAGE))
			return List.of(SinkClass.EXCEPTION_MESSAGE);
		return collection.contains(SinkClass.STRING) ? List.of(SinkClass.STRING) : List.of();
	}

	@Override
	public <T> Sink<T> getSink(SinkType sinkType, SinkClass sinkClass) {
		return switch (sinkType) {
			case JAVA -> this::setDecompilation;
			case EXCEPTION -> this::handleException;
			default -> t -> {
			};
		};
	}

	private <T> void handleException(@Nullable T value) {
		if (value instanceof SinkReturns.ExceptionMessage message) {
			exception = message.getThrownException();
			if (exception == null)
				exception = new IllegalStateException(message.getMessage());
			logger.error("CFR error in '{}': {}", message.getPath(), message.getMessage(), exception);
		} else if (value != null) {
			exception = new IllegalStateException(value.toString());
			logger.error("CFR error", exception);
		}
	}

	private <T> void setDecompilation(T value) {
		decompile = value.toString();
	}

	/**
	 * @return Decompiled class content.
	 */
	@Nullable
	public String getDecompilation() {
		return decompile;
	}

	/**
	 * @return Failure reason.
	 */
	@Nullable
	public Throwable getException() {
		return exception;
	}
}
