package software.coley.recaf.services.deobfuscation;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import software.coley.recaf.services.deobfuscation.transform.generic.OpaquePredicateFoldingTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class OpaquePredicateFoldingTransformerTest extends TransformerTestBase {
	private static final List<Class<? extends JvmClassTransformer>> PLAN = List.of(OpaquePredicateFoldingTransformer.class);

	@Test
	void foldsArithmeticAndSelfComparisonsWhileKeepingThrowingOperations() {
		assemble("""
				.method public static example ()I {
				    code: {
				        iconst_0
				        invokestatic Example.check (I)I
				        iconst_1
				        invokestatic Example.check (I)I
				        iadd
				        ireturn
				    }
				}
				.method static check (I)I {
				    parameters: { divisor },
				    exceptions: { { Start, End, Catch, Ljava/lang/ArithmeticException; } },
				    code: {
				    Start:
				        iconst_2
				        iconst_3
				        iadd
				        ifeq Junk
				        iload divisor
				        iload divisor
				        if_icmpne Junk
				        iconst_1
				        iload divisor
				        idiv
				        dup
				        if_icmpne Junk
				        iconst_1
				    End:
				        ireturn
				    Junk:
				        bipush 99
				        ireturn
				    Catch:
				        pop
				        bipush 10
				        ireturn
				    }
				}
				""", false);
		assertEquals(11, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		transformAndApply(PLAN);
		assertEquals(11, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		assertTrue(opcodes("check").containsAll(List.of(IDIV, POP)));
		assertFalse(opcodes("check").contains(IFEQ));
		assertFalse(opcodes("check").contains(IF_ICMPNE));
	}

	@Test
	void keepsIncomingStackInputsAndFoldsTheJoin() {
		assemble("""
				.method public static example ()I {
				    code: {
				        iconst_0
				        invokestatic Example.check (I)I
				        iconst_1
				        invokestatic Example.check (I)I
				        iadd
				        ireturn
				    }
				}
				.method static check (I)I {
				    parameters: { condition },
				    code: {
				        iload condition
				        ifeq Other
				        iconst_5
				        goto Join
				    Other:
				        iconst_3
				        iconst_2
				        iadd
				    Join:
				        ifeq Junk
				        bipush 7
				        ireturn
				    Junk:
				        bipush 99
				        ireturn
				    }
				}
				""", false);
		assertEquals(14, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		transformAndApply(PLAN);
		assertEquals(14, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		assertEquals(1, opcodes("check").stream().filter(op -> op == IFEQ).count());
		assertTrue(opcodes("check").contains(POP));
	}

	@Test
	void keepsArrayContentsUnknownAcrossCallsAndFoldsArrayNullCheck() {
		compileFull(CLASS_NAME, """
				public class Example {
				    static void fill(int[] array) { array[0] = 5; }
				    public static int example() {
				        int[] array = new int[1];
				        if (array == null) return -1;
				        fill(array);
				        return array[0] == 0 ? 0 : 7;
				    }
				}
				""");
		assertEquals(7, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		transformAndApply(PLAN);
		assertEquals(7, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		assertFalse(opcodes("example").contains(IFNONNULL));
		assertTrue(opcodes("example").contains(IFNE));
	}

	@Test
	void keepsNullableDynamicConstantsAndTheirBootstrap() throws Exception {
		putClass(CLASS_NAME, node -> {
			node.version = V17;
			var method = node.visitMethod(ACC_PUBLIC | ACC_STATIC, "example", "()I", null, null);
			method.visitCode();
			var nullConstant = new ConstantDynamic("value", "Ljava/lang/Object;", new Handle(H_INVOKESTATIC,
					"java/lang/invoke/ConstantBootstraps", "nullConstant",
					"(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Object;", false));
			method.visitLdcInsn(nullConstant);
			Label nonNull = new Label();
			method.visitJumpInsn(IFNONNULL, nonNull);
			method.visitInsn(ICONST_1);
			method.visitInsn(IRETURN);
			method.visitLabel(nonNull);
			method.visitFrame(F_SAME, 0, null, 0, null);
			method.visitInsn(ICONST_0);
			method.visitInsn(IRETURN);
			method.visitMaxs(1, 0);
			method.visitEnd();
		});

		assertEquals(1, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		var result = newApplier().transformJvm(PLAN);
		assertTrue(result.getTransformerFailures().isEmpty(), () -> result.getTransformerFailures().toString());
		assertTrue(result.getTransformedClasses().isEmpty());
	}

	@Test
	void evaluatesClassLiteralsEvenWhenTheirNullCheckIsKnown() {
		assemble("""
				.method public static example ()I {
				    exceptions: { { Start, End, Catch, Ljava/lang/NoClassDefFoundError; } },
				    code: {
				    Start:
				        ldc Lmissing/ResolutionTarget;
				        ifnull Null
				    End:
				        iconst_1
				        ireturn
				    Null:
				        iconst_0
				        ireturn
				    Catch:
				        pop
				        bipush 9
				        ireturn
				    }
				}
				""", false);
		assertEquals(9, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		transformAndApply(PLAN);
		assertEquals(9, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		assertTrue(opcodes("example").contains(LDC));
		assertFalse(opcodes("example").contains(IFNULL));
	}

	@Test
	void foldsFloatComparisonsWithJvmSignedZeroSemantics() {
		assemble("""
				.method public static example ()I {
				    code: {
				        fconst_0
				        fneg
				        fconst_0
				        fcmpg
				        ifne Junk
				        dconst_0
				        dneg
				        dstore zero
				        dload zero
				        dconst_0
				        dcmpl
				        ifne Junk
				        iconst_1
				        ireturn
				    Junk:
				        iconst_0
				        ireturn
				    }
				}
				""", false);
		assertEquals(1, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		transformAndApply(PLAN);
		assertEquals(1, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		assertFalse(opcodes("example").contains(IFNE));
	}

	@Test
	void writesOlderClassesThatStillContainLegacySubroutines() {
		putClass(CLASS_NAME, node -> {
			node.version = V1_5;
			var example = node.visitMethod(ACC_PUBLIC | ACC_STATIC, "example", "()I", null, null);
			Label subroutine = new Label();
			Label fallback = new Label();
			example.visitCode();
			example.visitInsn(ICONST_1);
			example.visitInsn(ICONST_2);
			example.visitInsn(IADD);
			example.visitJumpInsn(IFEQ, fallback);
			example.visitMethodInsn(INVOKESTATIC, CLASS_NAME, "legacy", "()I", false);
			example.visitInsn(IRETURN);
			example.visitLabel(fallback);
			example.visitInsn(ICONST_0);
			example.visitInsn(IRETURN);
			example.visitMaxs(2, 0);
			example.visitEnd();

			var legacy = node.visitMethod(ACC_PUBLIC | ACC_STATIC, "legacy", "()I", null, null);
			legacy.visitCode();
			legacy.visitInsn(ICONST_0);
			legacy.visitVarInsn(ISTORE, 0);
			legacy.visitJumpInsn(JSR, subroutine);
			legacy.visitVarInsn(ILOAD, 0);
			legacy.visitInsn(IRETURN);
			legacy.visitLabel(subroutine);
			legacy.visitVarInsn(ASTORE, 1);
			legacy.visitIincInsn(0, 9);
			legacy.visitVarInsn(RET, 1);
			legacy.visitMaxs(1, 2);
			legacy.visitEnd();
		});
		assertEquals(9, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		transformAndApply(PLAN);
		assertEquals(9, invokeStatic(CLASS_NAME, "example", CLASS_NAME));
		assertFalse(opcodes("example").contains(IFEQ));
		assertTrue(opcodes("legacy").containsAll(List.of(JSR, RET)));
	}

	private List<Integer> opcodes(String methodName) {
		ClassNode node = new ClassNode();
		get(CLASS_NAME).getClassReader().accept(node, 0);
		return node.methods.stream().filter(method -> methodName.equals(method.name))
				.flatMap(method -> Arrays.stream(method.instructions.toArray())).map(AbstractInsnNode::getOpcode).toList();
	}
}
