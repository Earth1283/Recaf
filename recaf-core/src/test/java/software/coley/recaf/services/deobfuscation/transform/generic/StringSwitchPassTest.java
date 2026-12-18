package software.coley.recaf.services.deobfuscation.transform.generic;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.recaf.util.AsmInsnUtil;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class StringSwitchPassTest {
	@Test
	void recoversOnlyMatchingPureLabels() {
		for (boolean sideEffect : new boolean[]{false, true}) {
			var decoder = decoder(sideEffect);
			var pass = new StringSwitchPass(name -> decoder, factory());
			var mismatch = dispatch("B".hashCode());
			assertFalse(pass.simplify(mismatch));
			var match = dispatch("A".hashCode());
			assertEquals(!sideEffect, pass.simplify(match));
			var argument = match.instructions.get(5);
			if (sideEffect)
				assertInstanceOf(MethodInsnNode.class, argument);
			else
				assertEquals("A", assertInstanceOf(LdcInsnNode.class, argument).cst);
			assertFalse(pass.simplify(match));
		}
	}

	@Test
	void foldsContiguousRotationButNeverCrossesAnEntryPoint() {
		for (boolean boundary : new boolean[]{false, true}) {
			var method = dispatch(0);
			method.visitLdcInsn(1234);
			method.visitInsn(ICONST_2);
			if (boundary) method.visitLabel(new Label());
			method.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "rotateLeft", "(II)I", false);
			method.visitInsn(ICONST_3);
			method.visitInsn(IXOR);
			var pass = new StringSwitchPass(name -> null, factory());
			assertEquals(!boundary, pass.simplify(method));
			if (!boundary)
				assertEquals(Integer.rotateLeft(1234, 2) ^ 3, AsmInsnUtil.getConstIntValue(method.instructions.getLast()));
		}
	}

	private static MethodNode dispatch(int hash) {
		var method = new MethodNode(ACC_STATIC, "run", "(Ljava/lang/String;)Z", null, null);
		Label bucket = new Label(), other = new Label();
		method.visitVarInsn(ALOAD, 0);
		method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "hashCode", "()I", false);
		method.visitLookupSwitchInsn(other, new int[]{hash}, new Label[]{bucket});
		method.visitLabel(bucket);
		method.visitVarInsn(ALOAD, 0);
		method.visitMethodInsn(INVOKESTATIC, "Owner", "label", "()Ljava/lang/String;", false);
		method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false);
		method.visitInsn(IRETURN);
		method.visitLabel(other);
		method.visitInsn(ICONST_0);
		method.visitInsn(IRETURN);
		return method;
	}

	private static ClassNode factory() {
		var node = new ClassNode();
		node.name = "Owner";
		var method = node.visitMethod(ACC_STATIC, "label", "()Ljava/lang/String;", null, null);
		method.visitInsn(ICONST_1);
		method.visitIntInsn(NEWARRAY, T_BYTE);
		method.visitInsn(DUP);
		method.visitInsn(ICONST_0);
		method.visitIntInsn(BIPUSH, 65);
		method.visitInsn(BASTORE);
		method.visitInsn(ICONST_0);
		method.visitMethodInsn(INVOKESTATIC, "Decoder", "decode", "([BI)Ljava/lang/String;", false);
		method.visitInsn(ARETURN);
		method.visitMaxs(4, 0);
		return node;
	}

	private static ClassNode decoder(boolean sideEffect) {
		var node = new ClassNode();
		node.name = "Decoder";
		var method = node.visitMethod(ACC_STATIC, "decode", "([BI)Ljava/lang/String;", null, null);
		if (sideEffect) {
			method.visitInsn(ICONST_1);
			method.visitFieldInsn(PUTSTATIC, "Decoder", "flag", "I");
		}
		method.visitTypeInsn(NEW, "java/lang/String");
		method.visitInsn(DUP);
		method.visitVarInsn(ALOAD, 0);
		method.visitFieldInsn(GETSTATIC, "java/nio/charset/StandardCharsets", "UTF_8", "Ljava/nio/charset/Charset;");
		method.visitMethodInsn(INVOKESPECIAL, "java/lang/String", "<init>", "([BLjava/nio/charset/Charset;)V", false);
		method.visitInsn(ARETURN);
		method.visitMaxs(4, 2);
		return node;
	}
}
