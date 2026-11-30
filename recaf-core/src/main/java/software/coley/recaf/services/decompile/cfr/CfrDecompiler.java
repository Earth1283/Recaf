package software.coley.recaf.services.decompile.cfr;

import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.benf.cfr.reader.Main;
import org.benf.cfr.reader.bytecode.analysis.structured.statement.StructuredComment;
import org.benf.cfr.reader.bytecode.analysis.types.JavaTypeInstance;
import org.benf.cfr.reader.state.ClassFileSourceWrapper;
import org.benf.cfr.reader.state.DCCommonState;
import org.benf.cfr.reader.state.TypeUsageInformation;
import org.benf.cfr.reader.util.CfrVersionInfo;
import org.benf.cfr.reader.util.DecompilerComment;
import org.benf.cfr.reader.util.getopt.OptionsImpl;
import org.benf.cfr.reader.util.output.Dumper;
import org.benf.cfr.reader.util.output.IllegalIdentifierDump;
import org.benf.cfr.reader.util.output.SinkDumperFactory;
import org.benf.cfr.reader.util.output.SummaryDumper;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.decompile.AbstractJvmDecompiler;
import software.coley.recaf.services.decompile.DecompileDiagnostic;
import software.coley.recaf.services.decompile.DecompileResult;
import software.coley.recaf.services.decompile.DecompilationRetryBudget;
import software.coley.recaf.services.workspace.WorkspaceManager;
import software.coley.recaf.util.ReflectUtil;
import software.coley.recaf.workspace.model.Workspace;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CFR decompiler implementation.
 *
 * @author Matt Coley
 */
@ApplicationScoped
public class CfrDecompiler extends AbstractJvmDecompiler {
	public static final String NAME = "CFR";
	private static final Pattern METHOD_FAILURE = Pattern.compile("(?m)^\\h*\\* This method has failed to decompile\\.");
	private static final Pattern UNSTRUCTURED_CODE = Pattern.compile("(?m)^\\h*\\* Unable to fully structure code");
	private static final Pattern UNSTRUCTURED_JUMP = Pattern.compile("(?m)\\*\\* GOTO lbl\\d+\\h*$");
	private static final Pattern PSEUDOCODE = Pattern.compile("(?m)\\*\\* [^\\r\\n]*$");
	private static final String TOO_OPTIMISTIC_SWITCH = "SwitchStringRewriter$TooOptimisticMatchException";
	private final CfrConfig config;

	/**
	 * New CFR decompiler instance.
	 *
	 * @param workspaceManager
	 * 		Workspace manager.
	 * @param config
	 * 		Config instance.
	 */
	@Inject
	public CfrDecompiler(@Nonnull WorkspaceManager workspaceManager, @Nonnull CfrConfig config) {
		super(NAME, CfrVersionInfo.VERSION, config);
		this.config = config;

		workspaceManager.addWorkspaceCloseListener(workspace -> cleanup());

		// TODO: Update CFR when https://github.com/leibnitz27/cfr/issues/361 is fixed
	}

	@Nonnull
	@Override
	protected DecompileResult decompileInternal(@Nonnull Workspace workspace, @Nonnull JvmClassInfo classInfo) {
		Map<String, String> options = config.toMap();
		DecompilationRetryBudget budget = DecompilationRetryBudget.inspect(classInfo);
		if (!budget.allowsCfrMethodRecovery())
			options.putIfAbsent("recover", "false");
		SinkFactoryImpl sink = analyse(workspace, classInfo, options);
		String decompile = sink.getDecompilation();
		int configHash = getConfig().getHash();
		if (decompile == null) {
			Throwable exception = Objects.requireNonNullElseGet(sink.getException(), () -> {
				Throwable err = new IllegalStateException("CFR did not provide any output:\n- No decompilation output\n- No error message / trace");
				err.setStackTrace(new StackTraceElement[0]);
				return err;
			});
			return new DecompileResult(exception, configHash);
		}
		if (budget.allowsWholeClassRetry() && !Thread.currentThread().isInterrupted()
				&& decompile.contains(TOO_OPTIMISTIC_SWITCH) && !options.containsKey("decodestringswitch")) {
			Map<String, String> retryOptions = new HashMap<>(options);
			retryOptions.put("decodestringswitch", "false");
			SinkFactoryImpl retrySink = analyse(workspace, classInfo, retryOptions);
			String retryDecompile = retrySink.getDecompilation();
			if (retryDecompile != null && countFailures(retryDecompile) < countFailures(decompile)) {
				decompile = retryDecompile;
				sink = retrySink;
				options = retryOptions;
			}
		}
		// Extending a do-loop may absorb an edge CFR originally emitted as a raw jump.
		// Try it once on partial output and keep the retry only if it improves the emitted structure.
		if (budget.allowsWholeClassRetry() && !Thread.currentThread().isInterrupted() && sink.getException() == null
				&& !"false".equals(options.get("recover")) && !options.containsKey("aggressivedoextension")
				&& UNSTRUCTURED_CODE.matcher(decompile).find() && UNSTRUCTURED_JUMP.matcher(decompile).find()) {
			Map<String, String> retryOptions = new HashMap<>(options);
			retryOptions.put("aggressivedoextension", "true");
			SinkFactoryImpl retrySink = analyse(workspace, classInfo, retryOptions);
			String retryDecompile = retrySink.getDecompilation();
			if (retryDecompile != null && retrySink.getException() == null
					&& sink.getMethodDiagnostics().containsAll(retrySink.getMethodDiagnostics())
					&& countMatches(UNSTRUCTURED_JUMP, retryDecompile) < countMatches(UNSTRUCTURED_JUMP, decompile)
					&& countMatches(PSEUDOCODE, retryDecompile) <= countMatches(PSEUDOCODE, decompile)
					&& countMatches(UNSTRUCTURED_CODE, retryDecompile) <= countMatches(UNSTRUCTURED_CODE, decompile)
					&& countMatches(METHOD_FAILURE, retryDecompile) <= countMatches(METHOD_FAILURE, decompile)) {
				decompile = retryDecompile;
				sink = retrySink;
			}
		}
		var diagnostics = new ArrayList<>(sink.getMethodDiagnostics());
		if (countFailures(decompile) > diagnostics.size())
			diagnostics.add(new DecompileDiagnostic(null, "CFR could not reconstruct one or more method bodies.", null));
		if (sink.getException() != null)
			diagnostics.add(new DecompileDiagnostic(null, "CFR reported an error while producing source.", sink.getException()));
		// Disabling CFR's option also shows raw control characters. Reveal only visible literals by default.
		if (!options.containsKey("hideutf"))
			decompile = CfrLiteralUnicode.reveal(decompile);
		return new DecompileResult(filter(decompile), configHash).withDiagnostics(diagnostics);
	}

	private SinkFactoryImpl analyse(@Nonnull Workspace workspace, @Nonnull JvmClassInfo classInfo,
	                                @Nonnull Map<String, String> options) {
		String name = classInfo.getName();
		ClassSource source = new ClassSource(workspace, classInfo, info -> nestedClassView(workspace, name, info));
		SinkFactoryImpl sink = new SinkFactoryImpl();
		OptionsImpl cfrOptions = new OptionsImpl(options);
		DCCommonState state = new DCCommonState(cfrOptions, new ClassFileSourceWrapper(source));
		// CFR's single-class driver discards summaries. Use its normal source dumper with a method-aware summary.
		SinkDumperFactory dumpers = new SinkDumperFactory(sink, cfrOptions) {
			@Override
			public Dumper getNewTopLevelDumper(JavaTypeInstance type, SummaryDumper ignored,
			                                   TypeUsageInformation usage, IllegalIdentifierDump identifiers) {
				return super.getNewTopLevelDumper(type, sink.methodSummary(), usage, identifiers);
			}
		};
		Main.doClass(state, name, false, dumpers);
		return sink;
	}

	private static int countFailures(@Nonnull String source) {
		return countMatches(METHOD_FAILURE, source) + countMatches(UNSTRUCTURED_CODE, source);
	}

	private static int countMatches(@Nonnull Pattern pattern, @Nonnull String source) {
		Matcher matcher = pattern.matcher(source);
		int count = 0;
		while (matcher.find())
			count++;
		return count;
	}

	@Nonnull
	@Override
	public CfrConfig getConfig() {
		return (CfrConfig) super.getConfig();
	}

	private static void cleanup() {
		// Some CFR code through a chain of events assigns a container to this constant, and it
		// holds a reference to our ClassSource which has the workspace data in it.
		// That causes a memory leak, so we clear the container here after each decomp.
		StructuredComment.EMPTY_COMMENT.setContainer(null);
	}

	private static String filter(String decompile) {
		// CFR emits a 'Decompiled with CFR' header, which is annoying, so we'll remove that.
		int commentStart = decompile.indexOf("/*\n");
		int commentEnd = decompile.indexOf(" */\n");
		if (commentStart >= 0 && commentEnd > commentStart)
			decompile = decompile.substring(0, commentStart) + decompile.substring(commentEnd + 4);
		return decompile;
	}

	static {
		try {
			// Rewrite CFR comments to not say "use --option" since this is not a command line context.
			Field field = ReflectUtil.getDeclaredField(DecompilerComment.class, "comment");
			ReflectUtil.quietSet(DecompilerComment.RENAME_MEMBERS, field, "Duplicate member names detected");
			ReflectUtil.quietSet(DecompilerComment.ILLEGAL_IDENTIFIERS, field, "Illegal identifiers detected");
			ReflectUtil.quietSet(DecompilerComment.MALFORMED_SWITCH, field, "Recovered potentially malformed switches");
		} catch (Exception ex) {
			ex.printStackTrace();
		}
	}
}
