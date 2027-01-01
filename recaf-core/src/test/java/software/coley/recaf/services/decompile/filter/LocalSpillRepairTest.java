package software.coley.recaf.services.decompile.filter;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.recaf.util.bytecode.LocalVariableCopies;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class LocalSpillRepairTest {
	@Test
	void foldsOnlyTheProvenXorTestAndKeepsLiveIntermediateValues() throws Exception {
		for (boolean alias : new boolean[]{false, true}) {
			MethodNode method = method("(II)I");
			Label nonzero = new Label();
			int temp = alias ? 0 : 2;
			xor(method, 0, 1, temp);
			xor(method, temp, 1, 3);
			xor(method, 3, 0, 4);
			method.visitVarInsn(ILOAD, 4);
			method.visitJumpInsn(IFNE, nonzero);
			method.visitVarInsn(ILOAD, temp);
			method.visitInsn(IRETURN);
			method.visitLabel(nonzero);
			method.visitInsn(ICONST_M1);
			method.visitInsn(IRETURN);

			var test = repair(method);
			assertEquals(alias, Arrays.stream(method.instructions.toArray()).anyMatch(JumpInsnNode.class::isInstance));
			assertEquals(alias ? -1 : 13, test.invoke(null, 9, 4));
			assertEquals(9, test.invoke(null, 9, 0));
		}
	}

	@Test
	void duplicatePathsKeepTheSideEffectAndTheRealBranch() throws Exception {
		MethodNode method = method("(Ljava/lang/StringBuilder;I)I");
		Label second = new Label(), zero = new Label(), other = new Label();
		method.visitVarInsn(ALOAD, 0);
		method.visitVarInsn(ILOAD, 1);
		method.visitVarInsn(ISTORE, 1);
		method.visitVarInsn(ASTORE, 0);
		method.visitVarInsn(ALOAD, 0);
		method.visitVarInsn(ILOAD, 1);
		method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "append", "(I)Ljava/lang/StringBuilder;", false);
		method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/StringBuilder", "length", "()I", false);
		method.visitJumpInsn(IFEQ, second);
		for (int i = 0; i < 2; i++) {
			if (i == 1) method.visitLabel(second);
			method.visitVarInsn(ILOAD, 1);
			method.visitJumpInsn(IFEQ, zero);
			method.visitJumpInsn(GOTO, other);
		}
		method.visitLabel(other);
		method.visitInsn(ICONST_1);
		method.visitInsn(IRETURN);
		method.visitLabel(zero);
		method.visitInsn(ICONST_0);
		method.visitInsn(IRETURN);

		var test = repair(method);
		StringBuilder buffer = new StringBuilder();
		assertEquals(0, test.invoke(null, buffer, 0));
		assertEquals(1, test.invoke(null, buffer, -42));
		assertEquals("0-42", buffer.toString());
		assertEquals(1, Arrays.stream(method.instructions.toArray()).filter(JumpInsnNode.class::isInstance).count());
	}

	@Test
	void keepsWideLocalVisibleToHandlerAndDoesNotProtectAnInterveningDivision() throws Exception {
		MethodNode method = method("(JIII)J");
		Label first = new Label(), gap = new Label(), second = new Label(), end = new Label(), handler = new Label();
		method.visitTryCatchBlock(first, gap, handler, "java/lang/ArithmeticException");
		method.visitTryCatchBlock(second, end, handler, "java/lang/ArithmeticException");
		method.visitVarInsn(LLOAD, 0);
		method.visitVarInsn(ILOAD, 2);
		method.visitVarInsn(ISTORE, 2);
		method.visitVarInsn(LSTORE, 0);
		method.visitVarInsn(LLOAD, 0);
		method.visitInsn(LCONST_1);
		method.visitInsn(LADD);
		method.visitVarInsn(LSTORE, 5);
		method.visitLabel(first);
		method.visitVarInsn(LLOAD, 5);
		method.visitVarInsn(ILOAD, 2);
		method.visitInsn(I2L);
		method.visitInsn(LDIV);
		method.visitLabel(gap);
		method.visitVarInsn(ILOAD, 3);
		method.visitInsn(I2L);
		method.visitInsn(LDIV);
		method.visitLabel(second);
		method.visitVarInsn(ILOAD, 4);
		method.visitInsn(I2L);
		method.visitInsn(LDIV);
		method.visitLabel(end);
		method.visitInsn(LRETURN);
		method.visitLabel(handler);
		method.visitInsn(POP);
		method.visitVarInsn(LLOAD, 5);
		method.visitInsn(LRETURN);

		var test = repair(method);
		assertEquals(5L, test.invoke(null, 29L, 1, 2, 3));
		assertEquals(30L, test.invoke(null, 29L, 0, 2, 3));
		assertEquals(30L, test.invoke(null, 29L, 1, 2, 0));
		assertInstanceOf(ArithmeticException.class, assertThrows(InvocationTargetException.class,
				() -> test.invoke(null, 29L, 1, 0, 3)).getCause());
	}

	@Test
	void keepsRestoresAfterOverlappingWritesAndAcrossLabels() {
		MethodNode method = method("(JI)V");
		method.visitVarInsn(LLOAD, 0);
		method.visitVarInsn(ILOAD, 2);
		method.visitVarInsn(ISTORE, 1);
		method.visitVarInsn(LSTORE, 0);
		method.visitVarInsn(ILOAD, 2);
		method.visitLabel(new Label());
		method.visitVarInsn(ISTORE, 2);
		assertTrue(LocalVariableCopies.selfCopies(method.instructions).isEmpty());
	}

	private static MethodNode method(String descriptor) {
		return new MethodNode(ACC_PUBLIC | ACC_STATIC, "run", descriptor, null, null);
	}

	private static void xor(MethodNode method, int left, int right, int target) {
		method.visitVarInsn(ILOAD, left);
		method.visitVarInsn(ILOAD, right);
		method.visitInsn(IXOR);
		method.visitVarInsn(ISTORE, target);
	}

	// Only generated fixtures are loaded. Exercise both verification and runtime behavior.
	private static java.lang.reflect.Method repair(MethodNode method) throws Exception {
		ClassNode owner = new ClassNode();
		owner.visit(V17, ACC_PUBLIC, "test/Spills", null, "java/lang/Object", null);
		method.visitMaxs(8, 8);
		owner.methods.add(method);
		new LocalSpillRepair().repair(owner);
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		owner.accept(writer);
		byte[] bytes = writer.toByteArray();
		return new ClassLoader() {
			Class<?> define() {
				return defineClass(null, bytes, 0, bytes.length);
			}
		}.define().getDeclaredMethods()[0];
	}
}
