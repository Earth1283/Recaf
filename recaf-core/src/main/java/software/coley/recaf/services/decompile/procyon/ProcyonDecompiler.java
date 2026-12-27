package software.coley.recaf.services.decompile.procyon;

import com.google.gson.Gson;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.strobel.Procyon;
import com.strobel.assembler.metadata.Buffer;
import com.strobel.assembler.metadata.CompositeTypeLoader;
import com.strobel.assembler.metadata.ITypeLoader;
import com.strobel.assembler.metadata.MetadataSystem;
import com.strobel.assembler.metadata.TypeReference;
import com.strobel.decompiler.DecompilationOptions;
import com.strobel.decompiler.DecompilerSettings;
import com.strobel.decompiler.PlainTextOutput;
import com.strobel.decompiler.ast.AstCode;
import com.strobel.decompiler.languages.Language;
import com.strobel.decompiler.languages.Languages;
import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.decompile.AbstractJvmDecompiler;
import software.coley.recaf.services.decompile.DecompileDiagnostic;
import software.coley.recaf.services.decompile.DecompileResult;
import software.coley.recaf.services.decompile.filter.CheckedExceptionRethrow;
import software.coley.recaf.services.json.GsonProvider;
import software.coley.recaf.workspace.model.Workspace;

import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

/**
 * Procyon decompiler implementation.
 *
 * @author xDark
 */
@ApplicationScoped
public class ProcyonDecompiler extends AbstractJvmDecompiler {
	public static final String NAME = "Procyon";
	private final ProcyonConfig config;

	/**
	 * New Procyon decompiler instance.
	 *
	 * @param gsonProvider
	 * 		Gson provider to register deserialization with.
	 * @param config
	 * 		Config instance.
	 */
	@Inject
	public ProcyonDecompiler(@Nonnull GsonProvider gsonProvider, @Nonnull ProcyonConfig config) {
		super(NAME, Procyon.version(), config);
		this.config = config;

		// Support for mapping the 'language' model we store in the config.
		LanguageTypeAdapter adapter = new LanguageTypeAdapter();
		gsonProvider.addTypeAdapterFactory(new TypeAdapterFactory() {
			@Override
			@SuppressWarnings("unchecked")
			public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
				if (Language.class.isAssignableFrom(type.getRawType()))
					return (TypeAdapter<T>) adapter;
				return null;
			}
		});
	}

	@Nonnull
	@Override
	protected DecompileResult decompileInternal(@Nonnull Workspace workspace, @Nonnull JvmClassInfo classInfo) {
		return decompileType(workspace, classInfo, config.toSettings());
	}

	@Nonnull
	@Override
	public DecompileResult decompileJava(@Nonnull Workspace workspace, @Nonnull JvmClassInfo classInfo) {
		DecompilerSettings settings = config.toSettings();
		if (settings.getLanguage() != Languages.java())
			return new DecompileResult(config.getHash());
		return decompileWith(workspace, classInfo, (ws, info) -> decompileType(ws, info, settings));
	}

	@Nonnull
	private DecompileResult decompileType(@Nonnull Workspace workspace, @Nonnull JvmClassInfo classInfo,
	                                     @Nonnull DecompilerSettings settings) {
		String name = classInfo.getName();
		boolean java = settings.getLanguage() == Languages.java();
		byte[] bytecode = (java ? CheckedExceptionRethrow.forProcyon(classInfo) : classInfo).getBytecode();
		ITypeLoader loader = new CompositeTypeLoader(
				new TargetedTypeLoader(name, bytecode),
				new WorkspaceTypeLoader(workspace, info -> {
					JvmClassInfo nested = nestedClassView(workspace, name, info);
					return java ? CheckedExceptionRethrow.forProcyon(nested) : nested;
				})
		);
		settings.setTypeLoader(loader);
		MetadataSystem system = new MetadataSystem(loader);
		TypeReference ref = system.lookupType(name);
		DecompilationOptions decompilationOptions = new DecompilationOptions();
		decompilationOptions.setSettings(settings);
		StringWriter writer = new StringWriter();
		JavaDiagnosticOutput javaOutput = java ? new JavaDiagnosticOutput(writer) : null;
		settings.getLanguage().decompileType(ref.resolve(), javaOutput == null ? new PlainTextOutput(writer) : javaOutput, decompilationOptions);
		String decompile = writer.toString();
		int configHash = getConfig().getHash();
		if (decompile.isBlank())
			return new DecompileResult(new IllegalStateException("Missing decompilation output"), configHash);
		DecompileResult result = new DecompileResult(decompile, configHash);
		if (javaOutput != null)
			result = result.withDiagnostics(javaOutput.diagnostics());
		return result;
	}

	private static final class JavaDiagnosticOutput extends PlainTextOutput {
		private boolean failedMethod;
		private boolean hasGoto;
		private boolean hasInlinedBytecode;

		private JavaDiagnosticOutput(StringWriter writer) {
			super(writer);
		}

		@Override
		public void writeKeyword(String keyword) {
			// JavaOutputVisitor emits an unreconstructed GotoStatement as a keyword.
			hasGoto |= "goto".equals(keyword);
			super.writeKeyword(keyword);
		}

		@Override
		public void writeReference(String text, Object reference) {
			// JavaOutputVisitor emits InlinedBytecodeExpression references with an AstCode target.
			hasInlinedBytecode |= reference instanceof AstCode;
			super.writeReference(text, reference);
		}

		@Override
		public void writeComment(String text) {
			failedMethod |= "This method could not be decompiled.".equals(text.strip());
			super.writeComment(text);
		}

		private List<DecompileDiagnostic> diagnostics() {
			List<DecompileDiagnostic> diagnostics = new ArrayList<>(3);
			if (failedMethod)
				diagnostics.add(new DecompileDiagnostic(null, "Procyon could not reconstruct one or more method bodies.", null));
			if (hasGoto)
				diagnostics.add(new DecompileDiagnostic(null, "Procyon left goto statements in the Java output.", null));
			if (hasInlinedBytecode)
				diagnostics.add(new DecompileDiagnostic(null, "Procyon left bytecode instructions in the Java output.", null));
			return diagnostics;
		}
	}

	/**
	 * Type loader to load a single class file.
	 * Used as the first loader within a {@link CompositeTypeLoader} such that it overrides any
	 * following type loader that could also procure the same class info.
	 */
	private record TargetedTypeLoader(String name, byte[] data) implements ITypeLoader {
		@Override
		public boolean tryLoadType(String internalName, Buffer buffer) {
			if (internalName.equals(name)) {
				byte[] data = this.data;
				buffer.position(0);
				buffer.putByteArray(data, 0, data.length);
				buffer.position(0);
				return true;
			}
			return false;
		}
	}

	/**
	 * Adapter to read/write {@link Language} values from/to {@link ProcyonConfig}.
	 */
	private static class LanguageTypeAdapter extends TypeAdapter<Language> {
		@Override
		public void write(JsonWriter writer, Language language) throws IOException {
			writer.value(language.getName());
		}

		@Override
		public Language read(JsonReader reader) throws IOException {
			if (reader.hasNext()) {
				String name = reader.nextString();
				return Languages.all().stream()
						.filter(l -> l.getName().equals(name))
						.findFirst()
						.orElse(Languages.java());
			}
			return Languages.java();
		}
	}
}
