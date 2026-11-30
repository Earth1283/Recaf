package software.coley.recaf.services.decompile;

import com.strobel.decompiler.languages.Languages;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.properties.builtin.CachedDecompileProperty;
import software.coley.recaf.services.decompile.cfr.CfrDecompiler;
import software.coley.recaf.services.decompile.filter.JvmBytecodeFilter;
import software.coley.recaf.services.decompile.filter.OutputTextFilter;
import software.coley.recaf.services.decompile.procyon.ProcyonConfig;
import software.coley.recaf.services.decompile.procyon.ProcyonDecompiler;
import software.coley.recaf.services.decompile.vineflower.VineflowerDecompiler;
import software.coley.recaf.services.json.GsonProvider;
import software.coley.recaf.services.json.GsonProviderConfig;
import software.coley.recaf.services.workspace.io.ResourceImporter;
import software.coley.recaf.test.TestBase;
import software.coley.recaf.test.TestClassUtils;
import software.coley.recaf.workspace.model.BasicWorkspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class AutomaticJvmDecompilerTest extends TestBase {
	private final JvmClassInfo input = TestClassUtils.createEmptyClass("demo/Example");
	private final JvmDecompiler cfr = backend(CfrDecompiler.NAME);
	private final JvmDecompiler vineflower = backend(VineflowerDecompiler.NAME);
	private final ProcyonDecompiler procyon = mock(ProcyonDecompiler.class);
	private final AutomaticJvmDecompiler automatic;

	AutomaticJvmDecompilerTest() {
		when(procyon.getName()).thenReturn(ProcyonDecompiler.NAME);
		when(procyon.getVersion()).thenReturn("Test");
		when(procyon.getConfig()).thenReturn(new ProcyonConfig());
		automatic = new AutomaticJvmDecompiler(cfr, vineflower, procyon);
	}

	@Test
	void completeCfrOutputSkipsVineflower() {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		try {
			when(cfr.decompile(workspace, input)).thenReturn(new DecompileResult("class Example {}", 0));
			DecompileResult result = automatic.decompile(workspace, input);
			assertEquals("class Example {}", result.getText());
			assertEquals(CfrDecompiler.NAME, result.getDecompilerName());
			verify(vineflower, never()).decompile(any(), any());
			verify(procyon, never()).decompileJava(any(), any());
		} finally {
			workspace.close();
		}
	}

	@Test
	void retainsPrimaryPartialOutputUnlessOnlyTheRetryHasSource() {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		try {
			var method = new DecompileDiagnostic.Method(input.getName(), "example", "()V");
			var diagnostic = new DecompileDiagnostic(method, "CFR method failure", null);
			DecompileResult primaryPartial = new DecompileResult("class Primary {}", 0).withDiagnostics(List.of(diagnostic));
			DecompileResult alternatePartial = new DecompileResult("class Alternate {}", 0)
					.withDiagnostics(List.of(new DecompileDiagnostic(method, "Vineflower method failure", null)));
			when(cfr.decompile(workspace, input)).thenReturn(primaryPartial).thenThrow(new IllegalStateException());
			when(vineflower.decompile(workspace, input)).thenReturn(alternatePartial);
			when(procyon.decompileJava(workspace, input)).thenReturn(alternatePartial).thenThrow(new IllegalStateException());

			DecompileResult selectedPrimary = automatic.decompile(workspace, input);
			assertEquals(primaryPartial.getText(), selectedPrimary.getText());
			assertEquals(primaryPartial.getDiagnostics(), selectedPrimary.getDiagnostics());
			assertEquals(CfrDecompiler.NAME, selectedPrimary.getDecompilerName());
			DecompileResult selectedAlternate = automatic.decompile(workspace, input);
			assertEquals(alternatePartial.getText(), selectedAlternate.getText());
			assertEquals(alternatePartial.getDiagnostics(), selectedAlternate.getDiagnostics());
			assertEquals(VineflowerDecompiler.NAME, selectedAlternate.getDecompilerName());
		} finally {
			workspace.close();
		}
	}

	@Test
	void interruptionStopsRetry() {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		try {
			when(cfr.decompile(workspace, input)).thenAnswer(invocation -> {
				Thread.currentThread().interrupt();
				return new DecompileResult(new IllegalStateException(), 0);
			});
			try {
				assertEquals(DecompileResult.ResultType.FAILURE, automatic.decompile(workspace, input).getType());
				assertTrue(Thread.currentThread().isInterrupted());
				verify(vineflower, never()).decompile(workspace, input);
				verify(procyon, never()).decompileJava(workspace, input);
			} finally {
				Thread.interrupted();
			}
		} finally {
			workspace.close();
		}
	}

	@Test
	void cancelledVineflowerStopsBeforeProcyon() {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		try {
			when(cfr.decompile(workspace, input)).thenReturn(new DecompileResult(new IllegalStateException(), 0));
			when(vineflower.decompile(workspace, input)).thenThrow(new CancellationException());
			assertEquals(CfrDecompiler.NAME, automatic.decompile(workspace, input).getDecompilerName());
			verify(procyon, never()).decompileJava(workspace, input);
		} finally {
			workspace.close();
		}
	}

	@Test
	void usesPartialProcyonResultWhenItIsTheOnlySource() {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		try {
			var partial = new DecompileResult("class Partial {}", 0)
					.withDiagnostics(List.of(new DecompileDiagnostic(null, "Procyon method failure", null)));
			when(cfr.decompile(workspace, input)).thenThrow(new IllegalStateException());
			when(vineflower.decompile(workspace, input)).thenThrow(new IllegalStateException());
			when(procyon.decompileJava(workspace, input)).thenReturn(partial);
			DecompileResult result = automatic.decompile(workspace, input);
			assertEquals(ProcyonDecompiler.NAME, result.getDecompilerName());
			assertEquals(partial.getText(), result.getText());
			assertEquals(partial.getDiagnostics(), result.getDiagnostics());
		} finally {
			workspace.close();
		}
	}

	@Test
	void skipsProcyonConfiguredForBytecode() {
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		try {
			var config = new ProcyonConfig();
			var realProcyon = new ProcyonDecompiler(new GsonProvider(new GsonProviderConfig()), config);
			var automatic = new AutomaticJvmDecompiler(cfr, vineflower, realProcyon);
			when(cfr.decompile(workspace, input)).thenThrow(new IllegalStateException());
			when(vineflower.decompile(workspace, input)).thenThrow(new IllegalStateException());
			assertEquals(ProcyonDecompiler.NAME, automatic.decompile(workspace, input).getDecompilerName());
			config.getLanguageTarget().setValue(Languages.bytecode());
			assertEquals(CfrDecompiler.NAME, automatic.decompile(workspace, input).getDecompilerName());
		} finally {
			workspace.close();
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void managerKeepsDefaultAndAppliesFiltersAndCachingAcrossEngines() throws Exception {
		var config = new DecompilerManagerConfig();
		Instance<Decompiler> implementations = mock(Instance.class);
		when(implementations.iterator()).thenReturn(List.<Decompiler>of(cfr, vineflower, procyon).iterator());
		var manager = new DecompilerManager(config, implementations);
		assertSame(cfr, manager.getTargetJvmDecompiler());
		JvmDecompiler decompiler = manager.getJvmDecompiler(AutomaticJvmDecompiler.NAME);
		assertNotNull(decompiler);
		config.getPreferredJvmDecompiler().setValue(AutomaticJvmDecompiler.NAME);
		assertSame(decompiler, manager.getTargetJvmDecompiler());

		JvmClassInfo exported = TestClassUtils.createEmptyClass("demo/Exported");
		var workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input, exported));
		try {
			JvmBytecodeFilter inputFilter = spy(new DecompileManagerTest.TestJvmBytecodeFilter());
			OutputTextFilter textFilter = spy(new DecompileManagerTest.TestOutputTextFilter());
			manager.addJvmBytecodeFilter(inputFilter);
			manager.addOutputTextFilter(textFilter);
			when(cfr.decompile(eq(workspace), any())).thenReturn(new DecompileResult(new IllegalStateException(), 0));
			when(vineflower.decompile(eq(workspace), any())).thenReturn(new DecompileResult("class Alternate {}", 0));

			DecompileResult original = manager.decompile(workspace, input).get(5, TimeUnit.SECONDS);
			assertEquals(VineflowerDecompiler.NAME, original.getDecompilerName());
			assertSame(original, manager.decompile(workspace, input).get(5, TimeUnit.SECONDS));
			verify(procyon, never()).decompileJava(any(), any());
			verify(inputFilter, times(1)).filter(any(), any(), any());
			verify(textFilter, times(1)).filter(any(), any(), anyString());
			vineflower.getConfig().setHash(1);
			DecompileResult refreshed = manager.decompile(workspace, input).get(5, TimeUnit.SECONDS);
			assertNotSame(original, refreshed);
			assertNotEquals(original.getConfigHash(), refreshed.getConfigHash());
			cfr.getConfig().setHash(1);
			DecompileResult afterCfrConfigChange = manager.decompile(workspace, input).get(5, TimeUnit.SECONDS);
			assertNotSame(refreshed, afterCfrConfigChange);
			procyon.getConfig().setHash(1);
			assertNotSame(afterCfrConfigChange, manager.decompile(workspace, input).get(5, TimeUnit.SECONDS));

			var exportedResult = new AtomicReference<DecompileResult>();
			when(vineflower.decompile(eq(workspace), any())).thenThrow(new IllegalStateException());
			when(procyon.decompileJava(eq(workspace), any())).thenReturn(new DecompileResult("class Recovered {}", 0));
			manager.decompileBatch(decompiler, workspace, List.of(exported), Duration.ofSeconds(5),
					(info, result) -> exportedResult.set(result)).get(5, TimeUnit.SECONDS);
			assertEquals(ProcyonDecompiler.NAME, exportedResult.get().getDecompilerName());
			assertNull(CachedDecompileProperty.get(exported, decompiler));
		} finally {
			workspace.close();
		}
	}

	@ParameterizedTest
	@CsvSource({
			"LPC-Pro-2.0.4.jar, com/wikmor/lpcpro/database/ChannelDAO, Vineflower",
			"OpenLogin.jar, com/nickuc/openlogin/common/http/HttpClient, Vineflower",
			"Iris-3.8.1-1.20.1-1.21.10.jar, com/volmit/iris/core/scripting/kotlin/runner/resolver/LocalMavenDependenciesResolver, Procyon"
	})
	void retryRecoversRealPluginClasses(String jarName, String className, String expectedEngine) throws Exception {
		Path jar = Path.of("real-jars", jarName);
		if (!Files.isRegularFile(jar))
			jar = Path.of("..", "real-jars", jarName);
		assumeTrue(Files.isRegularFile(jar), "Missing fixture " + jar);
		var manager = recaf.get(DecompilerManager.class);
		var importer = recaf.get(ResourceImporter.class);
		var workspace = new BasicWorkspace(importer.importResource(jar));
		try {
			JvmClassInfo info = workspace.getPrimaryResource().getJvmClassBundle().get(className);
			assertNotNull(info);
			DecompileResult primary = manager.decompile(manager.getJvmDecompiler(CfrDecompiler.NAME), workspace, info)
					.get(15, TimeUnit.SECONDS);
			assertFalse(primary.getDiagnostics().isEmpty());
			DecompileResult alternate = manager.decompile(manager.getJvmDecompiler(expectedEngine), workspace, info)
					.get(15, TimeUnit.SECONDS);
			DecompileResult recovered = manager.decompile(manager.getJvmDecompiler(AutomaticJvmDecompiler.NAME), workspace, info)
					.get(15, TimeUnit.SECONDS);
			assertEquals(DecompileResult.ResultType.SUCCESS, recovered.getType());
			assertEquals(expectedEngine, recovered.getDecompilerName());
			assertTrue(recovered.getDiagnostics().isEmpty(), () -> recovered.getDiagnostics().toString());
			assertEquals(alternate.getText(), recovered.getText());
		} finally {
			workspace.close();
		}
	}

	private static JvmDecompiler backend(String name) {
		JvmDecompiler backend = mock(JvmDecompiler.class);
		when(backend.getName()).thenReturn(name);
		when(backend.getVersion()).thenReturn("Test");
		when(backend.getConfig()).thenReturn(new BaseDecompilerConfig(name));
		return backend;
	}
}
