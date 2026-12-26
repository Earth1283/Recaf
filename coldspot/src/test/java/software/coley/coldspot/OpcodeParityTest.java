package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.objectweb.asm.util.Printer;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.MapClassResolver;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

/** Compare trusted, test-generated class files with the host JVM, including shapes javac rarely emits. */
class OpcodeParityTest {
	private static final String NAME = "software/coley/coldspot/Parity";

	@Test
	void everyLegalStackShuffleShape() throws Exception {
		// Letters denote category-one (i) or category-two (l) operands, bottom to top.
		checkShape(POP, "ii", "i");
		checkShape(POP2, "il", "i");
		checkShape(POP2, "iii", "i");
		checkShape(DUP, "i", "ii");
		checkShape(DUP_X1, "ii", "iii");
		checkShape(DUP_X2, "iii", "iiii");
		checkShape(DUP_X2, "li", "ili");
		checkShape(DUP2, "ii", "iiii");
		checkShape(DUP2, "l", "ll");
		checkShape(DUP2_X1, "iii", "iiiii");
		checkShape(DUP2_X1, "il", "lil");
		checkShape(DUP2_X2, "iiii", "iiiiii");
		checkShape(DUP2_X2, "lii", "iilii");
		checkShape(DUP2_X2, "iil", "liil");
		checkShape(DUP2_X2, "ll", "lll");
		checkShape(SWAP, "ii", "ii");
	}

	private static void checkShape(int op, String before, String after) throws Exception {
		ClassWriter writer = writer();
		MethodVisitor code = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", "()I", null, null);
		code.visitCode();
		for (int i = 0; i < before.length(); i++) {
			code.visitInsn(ICONST_1 + i);
			if (before.charAt(i) == 'l') code.visitInsn(I2L);
		}
		code.visitInsn(op);
		for (int i = after.length() - 1; i >= 0; i--) {
			if (after.charAt(i) == 'l') code.visitInsn(L2I);
			code.visitVarInsn(ISTORE, i);
		}
		code.visitInsn(ICONST_0);
		for (int i = 0; i < after.length(); i++) {
			code.visitIntInsn(BIPUSH, 10);
			code.visitInsn(IMUL);
			code.visitVarInsn(ILOAD, i);
			code.visitInsn(IADD);
		}
		code.visitInsn(IRETURN);
		byte[] bytes = finish(writer, code);
		var vm = new ColdSpotVm(new MapClassResolver().addClass(bytes));
		var result = vm.execute(NAME, "run", "()I", List.of());
		assertFalse(result.truncatedByBudget());
		assertEquals(define(bytes).getMethod("run").invoke(null), number(result.returnValue()), Printer.OPCODES[op] + before);
	}

	@Test
	void arithmeticShiftsConversionsAndComparisons() throws Exception {
		String[] primitives = {"I", "J", "F", "D"};
		for (int op = IADD; op <= DNEG; op++) {
			String type = primitives[(op - IADD) % 4];
			numeric(op, type + (op < INEG ? type : ""), type);
		}
		for (int op = ISHL; op <= LXOR; op++) {
			String type = op % 2 == 0 ? "I" : "J";
			numeric(op, type + (op < IAND ? "I" : type), type);
		}
		for (int op = I2L; op <= I2S; op++) {
			String mnemonic = Printer.OPCODES[op];
			String from = mnemonic.substring(0, 1).replace('L', 'J');
			String to = mnemonic.substring(2).replace('L', 'J');
			numeric(op, from, op >= I2B ? "I" : to);
		}
		for (int op = LCMP; op <= DCMPG; op++)
			numeric(op, op == LCMP ? "JJ" : op <= FCMPG ? "FF" : "DD", "I");
	}

	private static void numeric(int op, String args, String ret) throws Exception {
		String desc = "(" + args + ")" + ret;
		Type[] types = Type.getArgumentTypes(desc);
		ClassWriter writer = writer();
		MethodVisitor code = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", desc, null, null);
		code.visitCode();
		int slot = 0;
		for (Type type : types) {
			code.visitVarInsn(type.getOpcode(ILOAD), slot);
			slot += type.getSize();
		}
		code.visitInsn(op);
		code.visitInsn(Type.getReturnType(desc).getOpcode(IRETURN));
		byte[] bytes = finish(writer, code);
		var vm = new ColdSpotVm(new MapClassResolver().addClass(bytes));
		var method = define(bytes).getDeclaredMethods()[0];
		for (Number a : cases(args.charAt(0))) {
			for (Number b : args.length() == 1 ? List.of(0) : cases(args.charAt(1))) {
				List<ColdValue> values = new ArrayList<>();
				values.add(value(a));
				if (args.length() > 1) values.add(value(b));
				String label = Printer.OPCODES[op] + " " + a + ", " + b;
				var actual = vm.execute(NAME, "run", desc, values);
				assertFalse(actual.truncatedByBudget(), label);
				try {
					Object expected = method.invoke(null, values.stream().map(OpcodeParityTest::number).toArray());
					assertFalse(actual.exceptionalExit(), label);
					assertEquals(expected, number(actual.returnValue()), label);
				} catch (InvocationTargetException ex) {
					assertInstanceOf(ArithmeticException.class, ex.getCause());
					assertTrue(actual.exceptionalExit(), label);
					assertFalse(actual.returnedNormally(), label);
				}
			}
		}
	}

	private static List<? extends Number> cases(char type) {
		return switch (type) {
			case 'I' -> List.of(Integer.MIN_VALUE, -129, -1, 0, 1, 2, 31, 32, 63, 64, 65535, Integer.MAX_VALUE);
			case 'J' -> List.of(Long.MIN_VALUE, -1L, 0L, 1L, 0x1234_5678_ABCD_EF01L, Long.MAX_VALUE);
			case 'F' -> List.of(Float.NaN, -0f, 0f, 1.5f, -0.25f, Float.MIN_VALUE, Float.MAX_VALUE,
					Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY);
			case 'D' -> List.of(Double.NaN, -0d, 0d, 1.5d, -0.25d, Double.MIN_VALUE, Double.MAX_VALUE,
					Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY);
			default -> throw new AssertionError();
		};
	}

	private static ColdValue value(Number n) {
		return switch (n) {
			case Integer i -> new ColdValue.ConcreteInt(i, Provenance.EMPTY);
			case Long l -> new ColdValue.ConcreteLong(l, Provenance.EMPTY);
			case Float f -> new ColdValue.ConcreteFloat(f, Provenance.EMPTY);
			case Double d -> new ColdValue.ConcreteDouble(d, Provenance.EMPTY);
			default -> throw new AssertionError();
		};
	}

	private static Number number(ColdValue value) {
		return switch (value) {
			case ColdValue.ConcreteInt i -> i.value();
			case ColdValue.ConcreteLong l -> l.value();
			case ColdValue.ConcreteFloat f -> f.value();
			case ColdValue.ConcreteDouble d -> d.value();
			default -> throw new AssertionError(value);
		};
	}

	private static ClassWriter writer() {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		writer.visit(V17, ACC_PUBLIC, NAME, null, "java/lang/Object", null);
		return writer;
	}

	private static byte[] finish(ClassWriter writer, MethodVisitor code) {
		code.visitMaxs(0, 0);
		code.visitEnd();
		writer.visitEnd();
		return writer.toByteArray();
	}

	private static Class<?> define(byte[] bytes) throws IllegalAccessException {
		return MethodHandles.lookup().defineHiddenClass(bytes, false).lookupClass();
	}
}
