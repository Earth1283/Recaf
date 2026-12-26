package software.coley.coldspot;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.program.WholeProgramAnalyzer;
import software.coley.coldspot.program.WholeProgramSimplifier;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;
import software.coley.coldspot.vm.ClassHierarchy;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

class InitializationAndEffectsTest {
	static class Trace {
		static int log;

		static int record(int x) {
			log = log * 10 + x;
			return x;
		}
	}

	interface First {
		int FIRST = Trace.record(2);

		default void run() {}
	}

	interface Plain {
		int UNUSED = Trace.record(9);
	}

	static class Parent {
		static final int VALUE = Trace.record(1);

		int virtual() {
			return 2;
		}
	}

	static class Child extends Parent implements First, Plain {
		static final int VALUE = Trace.record(3);

		@Override
		int virtual() {
			return 3;
		}
	}

	static class Broken {
		static int BAD = 1 / zero();

		static int zero() {
			return 0;
		}
	}

	static class Consumer {
		public static int order() {
			int ignored = Child.VALUE;
			return Trace.log;
		}

		public static int twice() {
			int result = 0;
			try {
				result = Broken.BAD;
			} catch (ExceptionInInitializerError ex) {
				result += 2;
			}
			try {
				result = Broken.BAD;
			} catch (NoClassDefFoundError ex) {
				result += 40;
			}
			return result;
		}

		public static int dispatch(Parent parent) {
			return parent.virtual();
		}

		public static int useParent() {
			return Parent.VALUE;
		}

		public static int typed() {
			try {
				fail();
				return 1;
			} catch (NullPointerException wrong) {
				return 2;
			} catch (IllegalArgumentException right) {
				return 3;
			}
		}

		private static void fail() {
			throw new NumberFormatException("bad");
		}
	}

	static class Conditional {
		static final int CHOICE;

		static {
			if (flag()) CHOICE = 31;
			else CHOICE = 37;
		}

		private static native boolean flag();
	}

	private MapClassResolver resolver;
	private ColdSpotVm vm;
	private ClassNode owner;

	@BeforeEach
	void setup() throws IOException {
		resolver = new MapClassResolver().addClass(Trace.class).addClass(Parent.class).addClass(First.class)
				.addClass(Plain.class).addClass(Child.class).addClass(Broken.class).addClass(Consumer.class)
				.addClass(Conditional.class);
		vm = new ColdSpotVm(resolver);
		owner = resolver.resolve(Type.getInternalName(Consumer.class));
	}

	@Test
	void initializesSuperclassesThenDefaultInterfacesAndWrapsFirstFailure() {
		check("order", 123);
		check("twice", 42);
		check("typed", 3);
	}

	@Test
	void unknownVirtualReceiverDoesNotSelectTheDeclaredImplementation() {
		MethodNode m = ClassHierarchy.findMethod(owner, "dispatch", "(" + Type.getDescriptor(Parent.class) + ")I");
		var result = vm.analyzeMethod(owner, m);
		assertInstanceOf(ColdValue.UnknownValue.class, result.returnValue());
		assertEquals(0, new ConstantFoldingPass().fold(owner, m, result));
	}

	@Test
	void constantsRequireAllNormalPathsAndUnobservableInitialization() {
		var facts = new WholeProgramAnalyzer(resolver, ColdConfig.DEFAULT).analyzeSummary(resolver.classes(), () -> false);
		assertFalse(facts.constantStaticFields().containsKey(new FieldKey(Type.getInternalName(Conditional.class), "CHOICE", "I")));
		assertFalse(facts.constantStaticFields().containsKey(new FieldKey(Type.getInternalName(Parent.class), "VALUE", "I")));
		new WholeProgramSimplifier().simplify(resolver.classes(), resolver, ColdConfig.DEFAULT, null, false);
		MethodNode method = ClassHierarchy.findMethod(owner, "useParent", "()I");
		assertTrue(java.util.Arrays.stream(method.instructions.toArray()).anyMatch(FieldInsnNode.class::isInstance));
	}

	@Test
	void externalCallsCannotLeaveStaleArrayFacts() {
		MethodNode method = new MethodNode(ACC_STATIC, "opaque", "([I)I", null, null);
		method.maxLocals = 1;
		method.visitVarInsn(ALOAD, 0);
		method.instructions.add(new MethodInsnNode(INVOKESTATIC, "external/Unknown", "mutate", "([I)V"));
		method.visitVarInsn(ALOAD, 0);
		method.visitInsn(ICONST_0);
		method.visitInsn(IALOAD);
		method.visitInsn(IRETURN);
		var heap = new ColdHeap();
		var array = heap.newArray("I", 1);
		var result = vm.execute(owner, method, List.of(new ColdValue.ObjectRef(array.id(), "[I", Provenance.EMPTY)), heap);
		assertEquals(ValueKind.INT, assertInstanceOf(ColdValue.UnknownValue.class, result.returnValue()).kind());
		assertTrue(result.externalEffects());
	}

	private void check(String name, int expected) {
		var result = vm.execute(owner, ClassHierarchy.findMethod(owner, name, "()I"), List.of());
		assertFalse(result.truncatedByBudget());
		assertFalse(result.exceptionalExit());
		assertEquals(expected, assertInstanceOf(ColdValue.ConcreteInt.class, result.returnValue(), name).value());
	}
}
