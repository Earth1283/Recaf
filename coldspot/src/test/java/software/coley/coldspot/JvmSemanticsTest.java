package software.coley.coldspot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.vm.ClassHierarchy;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.objectweb.asm.Opcodes.*;

class JvmSemanticsTest {
	interface Answer {
		default int get() {
			return 41;
		}
	}

	static class Parent {
		int value = 7;
	}

	static final class Child extends Parent implements Answer {
		int value = 13;
	}

	static class Samples {
		static int dispatch() {
			Child child = new Child();
			Answer answer = child;
			return (child instanceof Parent ? answer.get() : 0) + child.value - ((Parent) child).value;
		}

		static int matrix(int index) {
			int[][][] numbers = new int[2][3][];
			numbers[0][1] = new int[3];
			numbers[0][1][index] = 42;
			return numbers[1][1] == null ? numbers[0][1][index] + numbers.length : -1;
		}

		static int divide(int n) {
			return 20 / n;
		}

		static int catchDivide(int n) {
			try {
				return divide(n);
			} catch (NullPointerException wrong) {
				return -1;
			} catch (ArithmeticException ex) {
				return 42;
			}
		}

		static int rethrow(int n) {
			try {
				try {
					return 20 % n;
				} catch (ArithmeticException ex) {
					throw ex;
				}
			} catch (RuntimeException ex) {
				return 5;
			}
		}

		static int nullThrow() {
			try {
				throw null;
			} catch (NullPointerException ex) {
				return 19;
			}
		}

		static int implicitExceptions(int mode) {
			try {
				Object[] strings = new String[mode][];
				strings[1] = new String[0];
				if (mode == 2) strings[1] = new Object();
				if (mode == 3) return ((String) strings[1]).length();
				if (mode == 4) return strings[0].hashCode();
				return strings instanceof String[][] ? 42 : -1;
			} catch (NegativeArraySizeException ex) {
				return 10;
			} catch (ArrayIndexOutOfBoundsException ex) {
				return 11;
			} catch (ArrayStoreException ex) {
				return 12;
			} catch (ClassCastException ex) {
				return 13;
			} catch (NullPointerException ex) {
				return 14;
			}
		}

		static int unknownStore(int index) {
			int[] array = {1, 2};
			array[index] = 3;
			return array[0] == 1 ? 1 : 2;
		}

		static int constantOrThrow(int n) {
			int ignored = 42 / n;
			return 42;
		}

		static int call(int n) {
			try {
				return constantOrThrow(n);
			} catch (ArithmeticException ex) {
				return -1;
			}
		}

		static int compare(float a, double b) {
			return (a == 0f ? 10 : a > 0f ? 20 : 30) + (b == 0d ? 1 : b < 0d ? 2 : 3);
		}
	}

	private ColdSpotVm vm;
	private ClassNode owner;

	@BeforeEach
	void setup() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(Answer.class).addClass(Parent.class)
				.addClass(Child.class).addClass(Samples.class);
		owner = resolver.resolve(Type.getInternalName(Samples.class));
		vm = new ColdSpotVm(resolver);
	}

	private static ColdValue integer(int value) {
		return new ColdValue.ConcreteInt(value, Provenance.EMPTY);
	}

	private static void expect(ExecutionResult result, int expected) {
		assertThat(result.truncatedByBudget()).isFalse();
		assertThat(result.returnedNormally()).isTrue();
		assertThat(result.returnValue()).isInstanceOfSatisfying(ColdValue.ConcreteInt.class,
				value -> assertThat(value.value()).isEqualTo(expected));
	}

	@Test
	void agreesWithJvmForDispatchArraysAndTypedExceptions() {
		expect(vm.execute(owner.name, "dispatch", "()I", List.of()), Samples.dispatch());
		expect(vm.execute(owner.name, "nullThrow", "()I", List.of()), Samples.nullThrow());
		for (int n = -1; n <= 5; n++) {
			List<ColdValue> arg = List.of(integer(n));
			expect(vm.execute(owner.name, "catchDivide", "(I)I", arg), Samples.catchDivide(n));
			expect(vm.execute(owner.name, "rethrow", "(I)I", arg), Samples.rethrow(n));
			expect(vm.execute(owner.name, "implicitExceptions", "(I)I", arg), Samples.implicitExceptions(n));
			if (n >= 0 && n < 3) expect(vm.execute(owner.name, "matrix", "(I)I", arg), Samples.matrix(n));
		}
	}

	@Test
	void comparesSignedZerosInfinitiesAndNanLikeTheJvm() {
		for (float x : new float[]{-0f, 0f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
			for (double y : new double[]{-0d, 0d, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
				expect(vm.execute(owner.name, "compare", "(FD)I", List.of(new ColdValue.ConcreteFloat(x, Provenance.EMPTY),
						new ColdValue.ConcreteDouble(y, Provenance.EMPTY))), Samples.compare(x, y));
			}
		}
	}

	@Test
	void joinsMayThrowAndMayAliasPaths() {
		MethodNode call = ClassHierarchy.findMethod(owner, "call", "(I)I");
		ExecutionResult result = vm.analyzeMethod(owner, call);
		assertThat(result.truncatedByBudget()).isFalse();
		assertThat(result.returnValue()).isInstanceOf(ColdValue.AbstractInt.class);
		assertThat(new ConstantFoldingPass().fold(owner, call, result)).isZero();
		ExecutionResult store = vm.analyzeMethod(owner, ClassHierarchy.findMethod(owner, "unknownStore", "(I)I"));
		assertThat(store.returnValue()).isInstanceOf(ColdValue.AbstractInt.class);
	}

	@Test
	void supportsLegacySubroutinesAndWideLocals() {
		MethodNode code = new MethodNode(ACC_STATIC, "legacy", "()I", null, null);
		code.maxLocals = 513;
		LabelNode sub = new LabelNode();
		code.instructions.add(new InsnNode(ICONST_1));
		code.instructions.add(new JumpInsnNode(JSR, sub));
		code.instructions.add(new JumpInsnNode(JSR, sub));
		code.instructions.add(new InsnNode(IRETURN));
		code.instructions.add(sub);
		code.instructions.add(new VarInsnNode(ASTORE, 512));
		code.instructions.add(new InsnNode(ICONST_2));
		code.instructions.add(new InsnNode(IADD));
		code.instructions.add(new VarInsnNode(RET, 512));
		expect(vm.execute(owner, code, List.of()), 5);
	}

	@Test
	void narrowsArrayElementsAndIntegerReturns() {
		for (int[] row : new int[][]{{T_BYTE, BASTORE, BALOAD, -1}, {T_BOOLEAN, BASTORE, BALOAD, 1},
				{T_CHAR, CASTORE, CALOAD, 65535}, {T_SHORT, SASTORE, SALOAD, -1}}) {
			MethodNode code = new MethodNode(ACC_STATIC, "narrow", "()I", null, null);
			code.instructions.add(new InsnNode(ICONST_1));
			code.instructions.add(new IntInsnNode(NEWARRAY, row[0]));
			code.instructions.add(new InsnNode(DUP));
			code.instructions.add(new InsnNode(ICONST_0));
			code.instructions.add(new InsnNode(ICONST_M1));
			code.instructions.add(new InsnNode(row[1]));
			code.instructions.add(new InsnNode(ICONST_0));
			code.instructions.add(new InsnNode(row[2]));
			code.instructions.add(new InsnNode(IRETURN));
			expect(vm.execute(owner, code, List.of()), row[3]);
		}
		MethodNode code = new MethodNode(ACC_STATIC, "narrow", "()Z", null, null);
		code.instructions.add(new InsnNode(ICONST_2));
		code.instructions.add(new InsnNode(IRETURN));
		expect(vm.execute(owner, code, List.of()), 0);
	}

	@Test
	void failsClosedForResourceLimitsAndInvalidInstructions() {
		MethodNode code = new MethodNode(ACC_STATIC, "big", "()[[I", null, null);
		code.instructions.add(new IntInsnNode(SIPUSH, 32000));
		code.instructions.add(new IntInsnNode(SIPUSH, 32000));
		code.instructions.add(new MultiANewArrayInsnNode("[[I", 2));
		code.instructions.add(new InsnNode(ARETURN));
		assertThat(vm.execute(owner, code, List.of()).truncatedByBudget()).isTrue();
		code.instructions.clear();
		code.instructions.add(new InsnNode(202));
		assertThat(vm.execute(owner, code, List.of()).truncatedByBudget()).isTrue();
		code.instructions.clear();
		code.instructions.add(new VarInsnNode(RET, 1));
		assertThat(vm.execute(owner, code, List.of()).truncatedByBudget()).isTrue();
	}
}
