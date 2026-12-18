package software.coley.recaf.services.deobfuscation.transform.generic;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class TransparentRethrowPassTest {
	private static final String DESC = "(Ljava/lang/Exception;)Ljava/lang/Exception;";

	@Test
	void dropsSharedRethrowsButKeepsHandlerPriorityAndNestedCatches() {
		var pass = new TransparentRethrowPass(owner(false));
		var method = example(false, false);
		assertTrue(pass.remove(method));
		assertTrue(method.tryCatchBlocks.isEmpty());
		assertFalse(pass.remove(example(true, false)));
		assertFalse(pass.remove(example(false, true)));
	}

	@Test
	void keepsHelpersWithObservableWork() {
		var method = example(false, false);
		assertFalse(new TransparentRethrowPass(owner(true)).remove(method));
		assertEquals(2, method.tryCatchBlocks.size());
	}

	private static ClassNode owner(boolean logging) {
		ClassNode owner = new ClassNode();
		owner.name = "Example";
		var identity = owner.visitMethod(ACC_STATIC, "identity", DESC, null, null);
		if (logging)
			identity.visitMethodInsn(INVOKESTATIC, owner.name, "log", "()V", false);
		identity.visitVarInsn(ALOAD, 0);
		identity.visitInsn(ARETURN);
		return owner;
	}

	private static MethodNode example(boolean overlap, boolean nested) {
		MethodNode method = new MethodNode(ACC_STATIC, "run", "()V", null, null);
		Label start = new Label(), end = new Label(), handler = new Label(), recovery = new Label();
		method.visitTryCatchBlock(start, end, handler, "java/lang/RuntimeException");
		method.visitTryCatchBlock(start, end, handler, "java/lang/Exception");
		if (overlap || nested)
			method.visitTryCatchBlock(nested ? handler : start, nested ? recovery : end, recovery, null);
		method.visitLabel(start);
		method.visitMethodInsn(INVOKESTATIC, "Example", "work", "()V", false);
		method.visitLabel(end);
		method.visitInsn(RETURN);
		method.visitLabel(handler);
		method.visitMethodInsn(INVOKESTATIC, "Example", "identity", DESC, false);
		method.visitInsn(ATHROW);
		method.visitLabel(recovery);
		method.visitInsn(POP);
		method.visitInsn(RETURN);
		return method;
	}
}
