package software.coley.recaf.services.decompile;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.builder.JvmClassInfoBuilder;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.objectweb.asm.Opcodes.*;

class DecompilationRetryBudgetTest {
	@Test
	void rejectsWholeClassRetriesForOversizedMethods() {
		assertTrue(DecompilationRetryBudget.allowsRetry(classWithMethod(11_999, 0)));
		assertFalse(DecompilationRetryBudget.allowsRetry(classWithMethod(12_000, 0)));
	}

	@Test
	void skipsCfrMethodRecoveryForLargeMethodsWithManyBackwardJumps() {
		assertTrue(DecompilationRetryBudget.inspect(classWithMethod(4_096, 32)).allowsCfrMethodRecovery());
		assertTrue(DecompilationRetryBudget.inspect(classWithMethod(64, 64)).allowsCfrMethodRecovery());

		var budget = DecompilationRetryBudget.inspect(classWithMethod(4_096, 64));
		assertFalse(budget.allowsCfrMethodRecovery());
		assertTrue(budget.allowsWholeClassRetry());
	}

	private static JvmClassInfo classWithMethod(int padding, int loops) {
		var writer = new ClassWriter(0);
		writer.visit(V1_6, ACC_PUBLIC, "Example", null, "java/lang/Object", null);
		var method = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", "()V", null, null);
		method.visitCode();
		for (int i = 0; i < padding; i++)
			method.visitInsn(NOP);
		for (int i = 0; i < loops; i++) {
			var start = new Label();
			method.visitLabel(start);
			method.visitInsn(ICONST_0);
			method.visitJumpInsn(IFNE, start);
		}
		method.visitInsn(RETURN);
		method.visitMaxs(1, 0);
		method.visitEnd();
		writer.visitEnd();
		return new JvmClassInfoBuilder(writer.toByteArray()).build();
	}
}
