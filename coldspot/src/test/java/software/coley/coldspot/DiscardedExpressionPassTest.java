package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.DiscardedExpressionPass;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.objectweb.asm.Opcodes.*;

class DiscardedExpressionPassTest {
	@Test
	void stripsCompleteTreesAndKeepsTheLiveValueBelow() {
		MethodNode method = new MethodNode();
		method.visitInsn(ICONST_1);
		for (int i = 0; i < 5000; i++) {
			method.visitLdcInsn(i);
			method.visitInsn(ICONST_3);
			method.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "rotateRight", "(II)I", false);
			method.visitLdcInsn(1234567);
			method.visitInsn(IXOR);
			method.visitInsn(POP);
			method.visitInsn(LCONST_1);
			method.visitInsn(LCONST_0);
			method.visitInsn(LXOR);
			method.visitInsn(POP2);
		}
		method.visitInsn(IRETURN);
		assertEquals(50000, DiscardedExpressionPass.remove(method));
		assertEquals(ICONST_1, method.instructions.getFirst().getOpcode());
		assertEquals(IRETURN, method.instructions.getLast().getOpcode());
		assertEquals(0, DiscardedExpressionPass.remove(method));
	}

	@Test
	void keepsExceptionsSideEffectsAndBranchBoundaries() {
		MethodNode method = new MethodNode();
		method.visitInsn(ICONST_1);
		method.visitInsn(ICONST_0);
		method.visitInsn(IDIV);
		method.visitInsn(POP);
		method.visitInsn(ICONST_1);
		method.visitInsn(ICONST_0);
		method.visitMethodInsn(INVOKESTATIC, "plugin/Helper", "rotateRight", "(II)I", false);
		method.visitInsn(POP);
		method.visitInsn(ICONST_1);
		method.visitLabel(new Label());
		method.visitInsn(POP);
		assertEquals(0, DiscardedExpressionPass.remove(method));
	}
}
