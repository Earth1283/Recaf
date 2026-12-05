package software.coley.recaf.services.decompile;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.recaf.info.properties.builtin.CachedDecompileProperty;
import software.coley.recaf.util.StringUtil;

import java.util.List;
import java.util.Objects;

/**
 * Result for a {@link Decompiler} output.
 *
 * @author Matt Coley
 */
public class DecompileResult {
	private final String text;
	private final Throwable exception;
	private final ResultType type;
	private final int configHash;
	private final List<DecompileDiagnostic> diagnostics;
	private final String decompilerName;
	private final int simplifiedMethodCount;

	/**
	 * Constructor for a successful decompilation.
	 *
	 * @param text
	 * 		Decompiled text.
	 * @param configHash
	 * 		Value of {@link DecompilerConfig#getHash()} of associated decompiler.
	 * 		Used to determine if cached value in {@link CachedDecompileProperty} is up-to-date with current config.
	 */
	public DecompileResult(@Nonnull String text, int configHash) {
		this(text, null, ResultType.SUCCESS, configHash, List.of(), null, 0);
	}

	/**
	 * Constructor for a failed decompilation.
	 *
	 * @param exception
	 * 		Failure reason.
	 * @param configHash
	 * 		Value of {@link DecompilerConfig#getHash()} of associated decompiler.
	 * 		Used to determine if cached value in {@link CachedDecompileProperty} is up-to-date with current config.
	 */
	public DecompileResult(@Nonnull Throwable exception, int configHash) {
		this("// " + StringUtil.traceToString(exception).replace("\n", "\n// "), exception, ResultType.FAILURE, configHash, List.of(), null, 0);
	}

	/**
	 * Constructor for a skipped decompilation.
	 *
	 * @param configHash
	 * 		Value of {@link DecompilerConfig#getHash()} of associated decompiler.
	 * 		Used to determine if cached value in {@link CachedDecompileProperty} is up-to-date with current config.
	 */
	public DecompileResult(int configHash) {
		this(null, null, ResultType.SKIPPED, configHash, List.of(), null, 0);
	}

	/**
	 * Constructor for a skipped decompilation, with pre-defined text.
	 * Typically used for displaying feedback if the decompiler had an issue or timed out.
	 *
	 * @param text
	 * 		Decompiled text.
	 */
	public DecompileResult(@Nonnull String text) {
		this(text, null, ResultType.SKIPPED, 0, List.of(), null, 0);
	}

	/**
	 * Private constructor for wither operations.
	 *
	 * @param text
	 * 		Decompiled text.
	 * @param exception
	 * 		Failure reason.
	 * @param type
	 * 		Result type.
	 * @param configHash
	 * 		Hash of config used to decompile the code.
	 * @param diagnostics
	 * 		Problems reported by the decompiler.
	 * @param decompilerName
	 * 		Producing engine, when selected by a composite decompiler.
	 * @param simplifiedMethodCount
	 * 		Number of methods simplified in the input to the producing engine.
	 */
	private DecompileResult(String text, Throwable exception, ResultType type, int configHash,
	                        List<DecompileDiagnostic> diagnostics, String decompilerName, int simplifiedMethodCount) {
		this.text = text;
		this.exception = exception;
		this.type = type;
		this.configHash = configHash;
		this.diagnostics = diagnostics;
		this.decompilerName = decompilerName;
		this.simplifiedMethodCount = simplifiedMethodCount;
	}

	/**
	 * @param text
	 * 		New text content.
	 *
	 * @return Copy of result, with new text content.
	 */
	@Nonnull
	public DecompileResult withText(@Nonnull String text) {
		return new DecompileResult(text, exception, type, configHash, diagnostics, decompilerName, simplifiedMethodCount);
	}

	/**
	 * @param configHash
	 * 		New config hash value.
	 *
	 * @return Copy of result, with updated config hash.
	 */
	@Nonnull
	DecompileResult withConfigHash(int configHash) {
		if (this.configHash == configHash)
			return this;
		return new DecompileResult(text, exception, type, configHash, diagnostics, decompilerName, simplifiedMethodCount);
	}

	/**
	 * @param diagnostics
	 * 		Problems reported by the decompiler.
	 *
	 * @return Copy of result with the supplied diagnostics.
	 */
	@Nonnull
	public DecompileResult withDiagnostics(@Nonnull List<DecompileDiagnostic> diagnostics) {
		if (this.diagnostics.isEmpty() && diagnostics.isEmpty())
			return this;
		return new DecompileResult(text, exception, type, configHash, List.copyOf(diagnostics), decompilerName, simplifiedMethodCount);
	}

	@Nonnull
	DecompileResult withDecompilerName(@Nonnull String decompilerName) {
		return new DecompileResult(text, exception, type, configHash, diagnostics, decompilerName, simplifiedMethodCount);
	}

	@Nonnull
	DecompileResult withSimplifiedMethodCount(int count) {
		if (simplifiedMethodCount == count)
			return this;
		return new DecompileResult(text, exception, type, configHash, diagnostics, decompilerName, count);
	}

	/**
	 * @return Number of methods simplified in the bytecode used to produce this result.
	 */
	public int getSimplifiedMethodCount() {
		return simplifiedMethodCount;
	}

	/**
	 * @return Engine selected by a composite decompiler, or {@code null} when the requested engine was used directly.
	 */
	@Nullable
	public String getDecompilerName() {
		return decompilerName;
	}

	/**
	 * @return Problems reported even when a decompiler returned partial source.
	 */
	@Nonnull
	public List<DecompileDiagnostic> getDiagnostics() {
		return diagnostics;
	}

	/**
	 * @return Decompiled text.
	 * May be {@code null} when {@link #getType()} is not {@link ResultType#SUCCESS}.
	 */
	@Nullable
	public String getText() {
		return text;
	}

	/**
	 * @return Failure reason.
	 * May be {@code null} when {@link #getType()} is not {@link ResultType#FAILURE}.
	 */
	@Nullable
	public Throwable getException() {
		return exception;
	}

	/**
	 * @return Result type.
	 */
	@Nonnull
	public ResultType getType() {
		return type;
	}

	/**
	 * @return Value of {@link DecompilerConfig#getHash()} of associated decompiler.
	 * Used to determine if cached value in {@link CachedDecompileProperty} is up-to-date with current config.
	 */
	public int getConfigHash() {
		return configHash;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) return true;
		if (o == null || getClass() != o.getClass()) return false;

		DecompileResult that = (DecompileResult) o;

		if (configHash != that.configHash) return false;
		if (!Objects.equals(text, that.text)) return false;
		if (!Objects.equals(exception, that.exception)) return false;
		if (!diagnostics.equals(that.diagnostics)) return false;
		if (!Objects.equals(decompilerName, that.decompilerName)) return false;
		return type == that.type && simplifiedMethodCount == that.simplifiedMethodCount;
	}

	@Override
	public int hashCode() {
		int result = text != null ? text.hashCode() : 0;
		result = 31 * result + (exception != null ? exception.hashCode() : 0);
		result = 31 * result + type.hashCode();
		result = 31 * result + configHash;
		result = 31 * result + diagnostics.hashCode();
		result = 31 * result + Objects.hashCode(decompilerName);
		return 31 * result + simplifiedMethodCount;
	}

	/**
	 * Type of result.
	 */
	public enum ResultType {
		/**
		 * Successful decompilation.
		 */
		SUCCESS,
		/**
		 * Decompilation skipped for some reason. Likely due to a thread being cancelled.
		 */
		SKIPPED,
		/**
		 * Decompilation failed to emit any output.
		 */
		FAILURE
	}
}
