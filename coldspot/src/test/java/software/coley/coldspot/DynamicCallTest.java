package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.program.MethodKey;
import software.coley.coldspot.program.WholeProgramAnalyzer;
import software.coley.coldspot.program.WholeProgramSimplifier;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.ValueKind;
import software.coley.coldspot.vm.ClassHierarchy;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.util.List;
import java.util.function.IntUnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class DynamicCallTest {
	private static final String OWNER = Type.getInternalName(Sample.class);
	private final MapClassResolver resolver = new MapClassResolver().addClass(Sample.class);
	private final ColdSpotVm vm = new ColdSpotVm(resolver);
	private final ClassNode node = resolver.resolve(OWNER);

	DynamicCallTest() throws IOException {}

	static class Sample {
		static String format(int i, char c, long l, boolean b) {
			return "prefix\1" + i + ":" + c + "\2" + l + ":" + b;
		}

		public static String constant() {
			return format(42, 'A', 9000000000L, true);
		}

		private static int helper(int x) {
			return x + 1;
		}

		public static int lambda() {
			int offset = helper(3);
			IntUnaryOperator op = x -> x + offset;
			return op.applyAsInt(38);
		}

		public static IntUnaryOperator reference() {
			return Sample::helper;
		}

		static int typeQueries() {
			Object array = new String[1][2];
			return array.getClass() == String[][].class && String[][].class.getComponentType() == String[].class &&
					int.class.isPrimitive() && Object[].class.isInstance(array) &&
					CharSequence.class.isAssignableFrom(String.class) && array.getClass().getName().equals("[[Ljava.lang.String;") ? 42 : -1;
		}

		static int wrappers() {
			Integer a = Integer.valueOf(42);
			Integer b = Integer.valueOf(42);
			return a == b && Boolean.valueOf(true) == Boolean.TRUE ? a.intValue() : -1;
		}

		static int shimFaults() {
			int found = 0;
			try {
				"abc".charAt(-1);
			} catch (StringIndexOutOfBoundsException e) {
				found += 17;
			}
			try {
				Integer.parseInt("bad");
			} catch (NumberFormatException e) {
				found += 25;
			}
			return found;
		}

		static int overlappingCopy() {
			int[] values = {1, 2, 3, 4};
			System.arraycopy(values, 0, values, 1, 3);
			return values[1] * 100 + values[2] * 10 + values[3];
		}

		static int partialCopy() {
			Object[] values = {"start", new Object(), "end"};
			String[] output = {"", "", ""};
			try {
				System.arraycopy(values, 0, output, 0, 3);
			} catch (ArrayStoreException ex) {
				return output[0].length() + output[2].length();
			}
			return -1;
		}
	}

	@Test
	void concatRecipeAndCapturedLambda() {
		ExecutionResult string = vm.execute(OWNER, "constant", "()Ljava/lang/String;", List.of());
		ColdValue.ObjectRef ref = assertInstanceOf(ColdValue.ObjectRef.class, string.returnValue());
		assertEquals(Sample.constant(), assertInstanceOf(HeapObject.HeapString.class, string.finalHeap().getObject(ref.heapId())).value());
		assertResult("lambda", Sample.lambda());
	}

	@Test
	void classLiteralsAndArrayCopy() {
		assertResult("typeQueries", Sample.typeQueries());
		assertResult("overlappingCopy", Sample.overlappingCopy());
		assertResult("partialCopy", Sample.partialCopy());
		assertResult("wrappers", Sample.wrappers());
		assertResult("shimFaults", Sample.shimFaults());
	}

	private void assertResult(String name, int expected) {
		ExecutionResult result = vm.execute(OWNER, name, "()I", List.of());
		assertFalse(result.truncatedByBudget(), name);
		assertFalse(result.exceptionalExit(), name);
		assertEquals(expected, assertInstanceOf(ColdValue.ConcreteInt.class, result.returnValue(), name).value());
	}

	@Test
	void retainsIndirectTargetsAndDoesNotSpecializeFromOnlyTheDirectCall() {
		var program = new WholeProgramAnalyzer(resolver, ColdConfig.DEFAULT).analyze(resolver.classes());
		MethodKey key = new MethodKey(OWNER, "helper", "(I)I");
		assertTrue(program.reachableMethods().contains(key));
		assertFalse(program.specializedArguments().containsKey(key));
		new WholeProgramSimplifier().simplify(resolver.classes(), resolver, ColdConfig.DEFAULT, null, true);
		assertNotNull(ClassHierarchy.findMethod(node, "helper", "(I)I"));
	}

	@Test
	void foldsOnlyStandardConcatAndKeepsTheInputEffects() {
		String bootstrapDesc = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
		Handle concat = new Handle(H_INVOKESTATIC, "java/lang/invoke/StringConcatFactory", "makeConcat", bootstrapDesc, false);
		MethodNode method = new MethodNode(ACC_STATIC, "concat", "()Ljava/lang/String;", null, null);
		method.instructions.add(new InsnNode(ICONST_3));
		method.instructions.add(new LdcInsnNode(2L));
		method.instructions.add(new InvokeDynamicInsnNode("makeConcat", "(IJ)Ljava/lang/String;", concat));
		method.instructions.add(new InsnNode(ARETURN));
		ExecutionResult result = vm.analyzeMethod(node, method);
		assertEquals(1, new ConstantFoldingPass().fold(node, method, result));
		assertEquals(POP2, method.instructions.get(2).getOpcode());
		assertEquals(POP, method.instructions.get(3).getOpcode());
		assertEquals("32", ((LdcInsnNode) method.instructions.get(4)).cst);

		method.instructions.clear();
		Handle custom = new Handle(H_INVOKESTATIC, OWNER, "bootstrap", bootstrapDesc, false);
		method.instructions.add(new InvokeDynamicInsnNode("doSomething", "()V", custom));
		method.instructions.add(new LdcInsnNode("constant"));
		method.instructions.add(new InsnNode(ARETURN));
		node.methods.add(method);
		MethodNode caller = new MethodNode(ACC_STATIC, "caller", method.desc, null, null);
		caller.instructions.add(new MethodInsnNode(INVOKESTATIC, OWNER, method.name, method.desc));
		caller.instructions.add(new InsnNode(ARETURN));
		ExecutionResult opaque = vm.analyzeMethod(node, caller);
		assertFalse(opaque.impureCallSites().isEmpty());
		assertEquals(0, new ConstantFoldingPass().fold(node, caller, opaque));
	}

	@Test
	void invokesSymbolicMethodHandlesInsideColdSpot() {
		MethodNode method = new MethodNode(ACC_STATIC, "call", "()I", null, null);
		method.instructions.add(new LdcInsnNode(new Handle(H_INVOKESTATIC, OWNER, "helper", "(I)I", false)));
		method.instructions.add(new LdcInsnNode(41));
		method.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/invoke/MethodHandle", "invokeExact", "(I)I"));
		method.instructions.add(new InsnNode(IRETURN));
		ExecutionResult result = vm.execute(node, method, List.of());
		assertEquals(42, assertInstanceOf(ColdValue.ConcreteInt.class, result.returnValue()).value());
		assertTrue(result.calledMethods().contains(new MethodKey(OWNER, "helper", "(I)I")));
		method.instructions.clear();
		method.instructions.add(new LdcInsnNode(Type.getMethodType("(IDLjava/lang/String;)V")));
		method.instructions.add(new MethodInsnNode(INVOKEVIRTUAL, "java/lang/invoke/MethodType", "parameterCount", "()I"));
		method.instructions.add(new InsnNode(IRETURN));
		assertEquals(3, assertInstanceOf(ColdValue.ConcreteInt.class, vm.execute(node, method, List.of()).returnValue()).value());
	}

	@Test
	void modelsConstantBootstrapsAndOpaqueCategoryTwoConstants() {
		String prefix = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;";
		Handle nil = new Handle(H_INVOKESTATIC, "java/lang/invoke/ConstantBootstraps", "nullConstant", prefix + ")Ljava/lang/Object;", false);
		Handle cast = new Handle(H_INVOKESTATIC, "java/lang/invoke/ConstantBootstraps", "explicitCast",
				prefix + "Ljava/lang/Object;)Ljava/lang/Object;", false);
		Handle custom = new Handle(H_INVOKESTATIC, OWNER, "bootstrap", prefix + ")J", false);
		MethodNode m = new MethodNode(ACC_STATIC, "test", "()Ljava/lang/Object;", null, null);
		m.instructions.add(new LdcInsnNode(new ConstantDynamic("nothing", "Ljava/lang/Object;", nil)));
		m.instructions.add(new InsnNode(ARETURN));
		assertInstanceOf(ColdValue.NullRef.class, vm.execute(node, m, List.of()).returnValue());
		m.desc = "()J";
		m.instructions.clear();
		m.instructions.add(new LdcInsnNode(new ConstantDynamic("longValue", "J", cast, 42)));
		m.instructions.add(new InsnNode(LRETURN));
		assertEquals(42L, assertInstanceOf(ColdValue.ConcreteLong.class, vm.execute(node, m, List.of()).returnValue()).value());
		m.instructions.set(m.instructions.getFirst(), new LdcInsnNode(new ConstantDynamic("unknown", "J", custom)));
		ExecutionResult result = vm.execute(node, m, List.of());
		assertEquals(ValueKind.LONG, assertInstanceOf(ColdValue.UnknownValue.class, result.returnValue()).kind());
		assertTrue(result.externalEffects());
	}
}
