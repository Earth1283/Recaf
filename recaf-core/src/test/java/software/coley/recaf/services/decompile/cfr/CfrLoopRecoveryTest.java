package software.coley.recaf.services.decompile.cfr;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import software.coley.recaf.info.builder.JvmClassInfoBuilder;
import software.coley.recaf.services.decompile.DecompileDiagnostic;
import software.coley.recaf.services.decompile.DecompileResult;
import software.coley.recaf.services.workspace.BasicWorkspaceManager;
import software.coley.recaf.services.workspace.WorkspaceManagerConfig;
import software.coley.recaf.workspace.model.BasicWorkspace;
import software.coley.recaf.workspace.model.bundle.BasicJvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResourceBuilder;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class CfrLoopRecoveryTest {
	@Test
	void recoversLoopWithMultipleEntriesWhenUsingDefaultOptions() {
		var target = new JvmClassInfoBuilder(branchLoop()).build();
		var bundle = new BasicJvmClassBundle();
		bundle.initialPut(target);
		var workspace = new BasicWorkspace(new WorkspaceResourceBuilder().withJvmClassBundle(bundle).build());
		try {
			var config = new CfrConfig();
			var decompiler = new CfrDecompiler(new BasicWorkspaceManager(new WorkspaceManagerConfig()), config);
			config.getAggressivedoextension().setValue(CfrConfig.TrooleanOption.FALSE);
			var baseline = decompiler.decompile(workspace, target);
			assertEquals(DecompileResult.ResultType.SUCCESS, baseline.getType());
			assertTrue(baseline.getText().contains("** GOTO lbl"), baseline.getText());
			assertEquals(1, baseline.getDiagnostics().size());
			assertEquals(new DecompileDiagnostic.Method("BranchLoop", "walk", "(I)I"),
					baseline.getDiagnostics().getFirst().method());

			config.getAggressivedoextension().setValue(CfrConfig.TrooleanOption.DEFAULT);
			var recovered = decompiler.decompile(workspace, target);
			assertEquals(DecompileResult.ResultType.SUCCESS, recovered.getType());
			assertFalse(recovered.getText().contains("** GOTO lbl"), recovered.getText());
			assertTrue(recovered.getText().contains("do {"), recovered.getText());
			assertTrue(recovered.getDiagnostics().isEmpty(), recovered.getText());
			assertEquals(CfrConfig.TrooleanOption.DEFAULT, config.getAggressivedoextension().getValue());
		} finally {
			workspace.close();
		}
	}

	private static byte[] branchLoop() {
		var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		writer.visit(V1_8, ACC_PUBLIC | ACC_SUPER, "BranchLoop", null, "java/lang/Object", null);
		var method = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "walk", "(I)I", null, null);
		method.visitCode();

		// An inner loop over blocks 1, 2, and 4 can be entered through block 1 or 2 from block 0.
		// Each pair gives the successors for a negative and non-negative accumulator, respectively.
		int[][] successors = {{2, 1}, {2, 0}, {4, 3}, {0, 5}, {5, 1}};
		Label[] blocks = new Label[successors.length + 1];
		Arrays.setAll(blocks, index -> new Label());
		for (int index = 0; index < successors.length; index++) {
			method.visitLabel(blocks[index]);
			method.visitIincInsn(0, index + 1);
			method.visitVarInsn(ILOAD, 0);
			method.visitJumpInsn(IFLT, blocks[successors[index][0]]);
			method.visitJumpInsn(GOTO, blocks[successors[index][1]]);
		}
		method.visitLabel(blocks[successors.length]);
		method.visitVarInsn(ILOAD, 0);
		method.visitInsn(IRETURN);
		method.visitMaxs(0, 0);
		method.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}
}
