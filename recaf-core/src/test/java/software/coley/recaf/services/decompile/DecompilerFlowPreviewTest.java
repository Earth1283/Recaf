package software.coley.recaf.services.decompile;

import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.builder.JvmClassInfoBuilder;
import software.coley.recaf.info.properties.builtin.CachedDecompileProperty;
import software.coley.recaf.test.TestClassUtils;
import software.coley.recaf.workspace.model.Workspace;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.objectweb.asm.Opcodes.*;

class DecompilerFlowPreviewTest {
	@Test
	void removesAProvenDispatcherAndPreservesARuntimeSwitchInASeparateCache() throws Exception {
		JvmClassInfo input = dispatcherClass();
		byte[] original = input.getBytecode().clone();
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		JvmDecompiler engine = engine();
		DecompilerManager manager = manager(engine);
		when(engine.decompile(eq(workspace), any())).thenAnswer(invocation -> {
			JvmClassInfo info = invocation.getArgument(1);
			ClassNode node = new ClassNode();
			info.getClassReader().accept(node, 0);
			StringBuilder summary = new StringBuilder();
			for (var method : node.methods) {
				new Analyzer<>(new BasicVerifier()).analyze(node.name, method);
				boolean hasSwitch = false;
				for (var insn : method.instructions)
					hasSwitch |= insn instanceof LookupSwitchInsnNode || insn instanceof TableSwitchInsnNode;
				summary.append(method.name).append('=').append(hasSwitch).append('\n');
			}
			return new DecompileResult(summary.toString(), 0);
		});

		try {
			DecompileResult originalSource = manager.decompile(engine, workspace, input).get(5, TimeUnit.SECONDS);
			DecompileResult preview = manager.decompileSimplified(engine, workspace, input).get(5, TimeUnit.SECONDS);
			assertEquals("dispatch=true\nbyInput=true\n", originalSource.getText());
			assertEquals("dispatch=false\nbyInput=true\n", preview.getText());
			assertEquals(1, preview.getSimplifiedMethodCount());
			assertSame(preview, manager.decompileSimplified(engine, workspace, input).get(5, TimeUnit.SECONDS));
			assertSame(originalSource, manager.decompile(engine, workspace, input).get(5, TimeUnit.SECONDS));
			assertSame(input, workspace.getPrimaryResource().getJvmClassBundle().get(input.getName()));
			assertArrayEquals(original, input.getBytecode());
			verify(engine, times(2)).decompile(eq(workspace), any());
		} finally {
			workspace.close();
		}
	}

	@Test
	void keepsOriginalSourceWhenPreviewIntroducesDecompilerDiagnostics() throws Exception {
		JvmClassInfo input = dispatcherClass();
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		JvmDecompiler engine = engine();
		DecompilerManager manager = manager(engine);
		when(engine.decompile(eq(workspace), any())).thenAnswer(invocation -> {
			JvmClassInfo info = invocation.getArgument(1);
			return info == input ? new DecompileResult("complete", 0) :
					new DecompileResult("partial", 0).withDiagnostics(List.of(new DecompileDiagnostic(null, "failed method", null)));
		});

		try {
			DecompileResult result = manager.decompileSimplified(engine, workspace, input).get(5, TimeUnit.SECONDS);
			assertEquals("complete", result.getText());
			assertEquals(0, result.getSimplifiedMethodCount());
			assertSame(result, manager.decompile(engine, workspace, input).get(5, TimeUnit.SECONDS));
		} finally {
			workspace.close();
		}
	}

	@Test
	void interactiveTimeoutInterruptsWorkAndDoesNotCacheTheResult() throws Exception {
		JvmClassInfo input = dispatcherClass();
		Workspace workspace = TestClassUtils.fromBundle(TestClassUtils.fromClasses(input));
		JvmDecompiler engine = engine();
		DecompilerManager manager = manager(engine);
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		when(engine.decompile(eq(workspace), any())).thenAnswer(invocation -> {
			started.countDown();
			try {
				release.await();
			} catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				interrupted.countDown();
			}
			return new DecompileResult("late output", 0);
		});
		try {
			var pending = manager.decompileSimplified(engine, workspace, input);
			assertTrue(started.await(5, TimeUnit.SECONDS));
			pending.orTimeout(10, TimeUnit.MILLISECONDS);
			assertInstanceOf(TimeoutException.class, assertThrows(ExecutionException.class,
					() -> pending.get(5, TimeUnit.SECONDS)).getCause());
			assertTrue(interrupted.await(5, TimeUnit.SECONDS));
			assertNull(CachedDecompileProperty.get(input, engine, true));
		} finally {
			release.countDown();
			workspace.close();
		}
	}

	private static JvmDecompiler engine() {
		JvmDecompiler engine = mock(JvmDecompiler.class);
		when(engine.getName()).thenReturn("Flow preview test engine");
		when(engine.getConfig()).thenReturn(NoopJvmDecompiler.getInstance().getConfig());
		return engine;
	}

	@SuppressWarnings("unchecked")
	private static DecompilerManager manager(JvmDecompiler engine) {
		Instance<Decompiler> implementations = mock(Instance.class);
		when(implementations.iterator()).thenReturn(List.<Decompiler>of(engine).iterator());
		return new DecompilerManager(new DecompilerManagerConfig(), implementations);
	}

	private static JvmClassInfo dispatcherClass() {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		writer.visit(V17, ACC_PUBLIC, "test/FlowPreview", null, "java/lang/Object", null);
		var dispatch = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "dispatch", "()I", null, null);
		Label selector = new Label(), first = new Label(), second = new Label(), fallback = new Label();
		dispatch.visitCode();
		dispatch.visitInsn(ICONST_1);
		dispatch.visitVarInsn(ISTORE, 0);
		dispatch.visitLabel(selector);
		dispatch.visitVarInsn(ILOAD, 0);
		dispatch.visitInsn(ICONST_4);
		dispatch.visitInsn(IXOR);
		dispatch.visitLookupSwitchInsn(fallback, new int[] {5, 6}, new Label[] {first, second});
		dispatch.visitLabel(first);
		dispatch.visitInsn(ICONST_2);
		dispatch.visitVarInsn(ISTORE, 0);
		dispatch.visitJumpInsn(GOTO, selector);
		dispatch.visitLabel(second);
		dispatch.visitIntInsn(BIPUSH, 42);
		dispatch.visitInsn(IRETURN);
		dispatch.visitLabel(fallback);
		dispatch.visitInsn(ICONST_M1);
		dispatch.visitInsn(IRETURN);
		dispatch.visitMaxs(0, 0);
		dispatch.visitEnd();

		var byInput = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "byInput", "(I)I", null, null);
		Label zero = new Label(), otherwise = new Label();
		byInput.visitCode();
		byInput.visitVarInsn(ILOAD, 0);
		byInput.visitLookupSwitchInsn(otherwise, new int[] {0}, new Label[] {zero});
		byInput.visitLabel(zero);
		byInput.visitInsn(ICONST_1);
		byInput.visitInsn(IRETURN);
		byInput.visitLabel(otherwise);
		byInput.visitInsn(ICONST_M1);
		byInput.visitInsn(IRETURN);
		byInput.visitMaxs(0, 0);
		byInput.visitEnd();
		writer.visitEnd();
		return new JvmClassInfoBuilder(writer.toByteArray()).build();
	}
}
