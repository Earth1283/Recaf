package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.util.CheckClassAdapter;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.analysis.DeadBranchEliminationPass;
import software.coley.coldspot.analysis.StackCleanupPass;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConstantFoldingAndDceTest {

	static class StringDecryptorFixture {
		private static String decrypt(int key, char[] encrypted) {
			char[] out = new char[encrypted.length];
			for (int i = 0; i < encrypted.length; i++) {
				out[i] = (char) (encrypted[i] ^ key);
			}
			return new String(out);
		}

		static String getSecret() {
			return decrypt(0x2A, new char[]{
					'c' ^ 0x2A,
					'o' ^ 0x2A,
					'l' ^ 0x2A,
					'd' ^ 0x2A
			});
		}
	}

	static class OpaquePredicateFixture {
		private static int opaqueZero(int x) {
			// Always even -> & 1 == 0 (proven via IntDomain)
			return (x * 2) & 1;
		}

		static String chooseBranch(int input) {
			if (opaqueZero(input) != 0 || (input | 1) == 0) {
				return "DEAD_BRANCH_SECRET";
			}
			return "LIVE_BRANCH_RESULT";
		}
	}

	static class ImpureCallFixture {
		static int counter = 0;

		private static int bumpAndReturn42() {
			counter++;
			return 42;
		}

		static int caller() {
			return bumpAndReturn42();
		}
	}

	@Test
	void foldsInterproceduralStringDecryptorCall() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(StringDecryptorFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(StringDecryptorFixture.class));
		assertThat(cn).isNotNull();
		MethodNode getSecret = findMethod(cn, "getSecret", "()Ljava/lang/String;");

		ColdSpotVm vm = new ColdSpotVm(resolver);
		ExecutionResult result = vm.analyzeMethod(cn, getSecret);
		assertThat(result.truncatedByBudget()).isFalse();

		int folded = new ConstantFoldingPass().fold(cn, getSecret, result);
		assertThat(folded).isEqualTo(1);

		int cleaned = new StackCleanupPass().cleanup(getSecret);
		assertThat(cleaned).isGreaterThan(0);

		// Verify INVOKESTATIC decrypt, POP, NEWARRAY, and CASTORE are all gone, leaving LDC "cold"
		List<AbstractInsnNode> insns = toList(getSecret);
		assertThat(insns).noneMatch(i -> i instanceof MethodInsnNode mi && mi.name.equals("decrypt"));
		assertThat(insns).noneMatch(i -> i.getOpcode() == Opcodes.POP
				|| i.getOpcode() == Opcodes.NEWARRAY
				|| i.getOpcode() == Opcodes.CASTORE);
		assertThat(insns).anyMatch(i -> i instanceof LdcInsnNode ldc && "cold".equals(ldc.cst));

		// Verify rewritten bytecode is valid and re-evaluates to "cold"
		byte[] verifiedBytes = verifyAndWrite(cn);
		MapClassResolver postResolver = new MapClassResolver().addClass(verifiedBytes);
		ExecutionResult postResult = new ColdSpotVm(postResolver).execute(
				cn.name, "getSecret", "()Ljava/lang/String;", List.of());
		assertThat(postResult.returnValue()).isInstanceOf(ColdValue.ObjectRef.class);
		ColdValue.ObjectRef ref = (ColdValue.ObjectRef) postResult.returnValue();
		HeapObject obj = postResult.finalHeap().getObject(ref.heapId());
		assertThat(obj).isInstanceOf(HeapObject.HeapString.class);
		assertThat(((HeapObject.HeapString) obj).value()).isEqualTo("cold");
	}

	@Test
	void eliminatesDeadBranchFromOpaquePredicate() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(OpaquePredicateFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(OpaquePredicateFixture.class));
		assertThat(cn).isNotNull();
		MethodNode chooseBranch = findMethod(cn, "chooseBranch", "(I)Ljava/lang/String;");

		ColdSpotVm vm = new ColdSpotVm(resolver);
		ExecutionResult result = vm.analyzeMethod(cn, chooseBranch);
		assertThat(result.truncatedByBudget()).isFalse();

		int changes = new DeadBranchEliminationPass().eliminate(cn, chooseBranch, result);
		assertThat(changes).isGreaterThan(0);
		new StackCleanupPass().cleanup(chooseBranch);

		List<AbstractInsnNode> insns = toList(chooseBranch);
		assertThat(insns).noneMatch(i -> i instanceof JumpInsnNode ji && ji.getOpcode() != Opcodes.GOTO);
		assertThat(insns).noneMatch(i -> i instanceof LdcInsnNode ldc && "DEAD_BRANCH_SECRET".equals(ldc.cst));
		assertThat(insns).anyMatch(i -> i instanceof LdcInsnNode ldc && "LIVE_BRANCH_RESULT".equals(ldc.cst));

		byte[] verifiedBytes = verifyAndWrite(cn);
		MapClassResolver postResolver = new MapClassResolver().addClass(verifiedBytes);
		ClassNode postCn = postResolver.resolve(cn.name);
		assertThat(postCn).isNotNull();
		MethodNode postMethod = findMethod(postCn, "chooseBranch", "(I)Ljava/lang/String;");
		ExecutionResult postResult = new ColdSpotVm(postResolver).analyzeMethod(postCn, postMethod);
		assertThat(postResult.returnValue()).isInstanceOf(ColdValue.ObjectRef.class);
		ColdValue.ObjectRef ref = (ColdValue.ObjectRef) postResult.returnValue();
		HeapObject obj = postResult.finalHeap().getObject(ref.heapId());
		assertThat(obj).isInstanceOf(HeapObject.HeapString.class);
		assertThat(((HeapObject.HeapString) obj).value()).isEqualTo("LIVE_BRANCH_RESULT");
	}

	@Test
	void preservesReachableHandlersAfterPruningEarlierInstructions() {
		ClassNode owner = new ClassNode();
		owner.name = "Example";
		MethodNode method = new MethodNode(Opcodes.ACC_STATIC, "run", "()V", null, null);
		LabelNode liveStart = new LabelNode();
		LabelNode liveEnd = new LabelNode();
		LabelNode liveHandler = new LabelNode();
		LabelNode deadStart = new LabelNode();
		LabelNode deadEnd = new LabelNode();
		LabelNode deadHandler = new LabelNode();
		method.instructions.add(new JumpInsnNode(Opcodes.GOTO, liveStart));
		method.instructions.add(deadStart);
		method.instructions.add(new InsnNode(Opcodes.NOP));
		method.instructions.add(deadEnd);
		method.instructions.add(deadHandler);
		method.instructions.add(new InsnNode(Opcodes.POP));
		method.instructions.add(new InsnNode(Opcodes.RETURN));
		method.instructions.add(liveStart);
		method.instructions.add(new InsnNode(Opcodes.NOP));
		method.instructions.add(liveEnd);
		method.instructions.add(new InsnNode(Opcodes.RETURN));
		method.instructions.add(liveHandler);
		InsnNode handlerPop = new InsnNode(Opcodes.POP);
		method.instructions.add(handlerPop);
		method.instructions.add(new InsnNode(Opcodes.RETURN));

		TryCatchBlockNode liveBlock = new TryCatchBlockNode(liveStart, liveEnd, liveHandler, null);
		method.tryCatchBlocks.add(liveBlock);
		method.tryCatchBlocks.add(new TryCatchBlockNode(deadStart, deadEnd, deadHandler, null));

		ExecutionResult result = new ColdSpotVm(new MapClassResolver()).analyzeMethod(owner, method);
		assertThat(new DeadBranchEliminationPass().eliminate(owner, method, result)).isEqualTo(3);
		assertThat(method.tryCatchBlocks).containsExactly(liveBlock);
		assertThat(toList(method)).contains(handlerPop);
	}

	@Test
	void refusesToFoldImpureStaticCall() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(ImpureCallFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(ImpureCallFixture.class));
		assertThat(cn).isNotNull();
		MethodNode caller = findMethod(cn, "caller", "()I");

		ColdSpotVm vm = new ColdSpotVm(resolver);
		ExecutionResult result = vm.analyzeMethod(cn, caller);
		assertThat(result.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(42);
		assertThat(result.impureCallSites()).isNotEmpty();

		int folded = new ConstantFoldingPass().fold(cn, caller, result);
		assertThat(folded).isZero();
		assertThat(toList(caller)).anyMatch(i -> i instanceof MethodInsnNode mi && mi.name.equals("bumpAndReturn42"));
	}

	private static MethodNode findMethod(ClassNode cn, String name, String desc) {
		return cn.methods.stream()
				.filter(m -> m.name.equals(name) && m.desc.equals(desc))
				.findFirst()
				.orElseThrow();
	}

	private static List<AbstractInsnNode> toList(MethodNode mn) {
		List<AbstractInsnNode> list = new ArrayList<>();
		for (AbstractInsnNode insn : mn.instructions) {
			list.add(insn);
		}
		return list;
	}

	private static byte[] verifyAndWrite(ClassNode cn) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cn.accept(cw);
		byte[] bytes = cw.toByteArray();
		StringWriter sw = new StringWriter();
		CheckClassAdapter.verify(new org.objectweb.asm.ClassReader(bytes), false, new PrintWriter(sw));
		assertThat(sw.toString()).doesNotContain("AnalyzerException");
		return bytes;
	}
}
