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
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.util.CheckClassAdapter;
import software.coley.coldspot.analysis.ConstantFoldingPass;
import software.coley.coldspot.analysis.DeadBranchEliminationPass;
import software.coley.coldspot.analysis.StackCleanupPass;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.IntDomain;
import software.coley.coldspot.value.LongDomain;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.LocalFlowAnalysis;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PathRefinementAndSwitchTest {

	static class PathFixture {
		static int narrowedRange(int x) {
			if (x >= 0 && x < 10) {
				if (x < 0) {
					return -100;
				}
				if (x == 15) {
					return -200;
				}
				return 1;
			}
			return 1;
		}

		static int narrowedNullness(String s) {
			if (s != null) {
				if (s == null) {
					return -1;
				}
				return 7;
			}
			return 7;
		}

		static int sharedCase(int x) {
			return switch (x) {
				case -2, 4 -> (x & 1) != 0 ? -1234 : 42;
				case 1 -> x != 1 ? -4321 : 42;
				case Integer.MAX_VALUE -> x < 0 ? -1234 : 42;
				default -> 42;
			};
		}

		static int consecutiveCases(int x) {
			return switch (x) {
				case 1, 2 -> x > 2 ? -2000 : 42;
				case 3 -> x == 3 ? 42 : -3000;
				case 4 -> x == 4 ? 42 : -4000;
				case 5 -> x == 5 ? 42 : -5000;
				default -> 42;
			};
		}

		static int tableSwitchMasked(int x) {
			int selector = x & 1; // 0 or 1
			switch (selector) {
				case 0 -> {
					return 11;
				}
				case 1 -> {
					return 11;
				}
				case 2 -> {
					return 999; // dead
				}
				default -> {
					return 888; // dead
				}
			}
		}

		static int lookupSwitchSingleTarget(int x) {
			int key = (x * 4) & 3; // always 0
			switch (key) {
				case 0 -> {
					return 42;
				}
				case 100 -> {
					return -1;
				}
				case 200 -> {
					return -2;
				}
				default -> {
					return -3;
				}
			}
		}
	}

	static class CrossBranchAndShimsFixture {
		private static String decodeUtf8Base64(String b64) {
			byte[] decoded = Base64.getDecoder().decode(b64);
			byte[] copy = Arrays.copyOf(decoded, decoded.length);
			return new StringBuffer(new String(copy, StandardCharsets.UTF_8)).toString().trim();
		}

		private String instanceHelper(int a) {
			return new StringBuilder("val=").append(Integer.toString(a + 1)).toString();
		}

		static String sameStringAcrossBranches(int flag) {
			if (flag > 0) {
				return decodeUtf8Base64("ICBoZWxsbyA="); // " hello " -> "hello"
			} else {
				return decodeUtf8Base64("ICBoZWxsbyA=");
			}
		}

		static String callPrivateInstanceHelper() {
			return new CrossBranchAndShimsFixture().instanceHelper(41);
		}
	}

	@Test
	void pathSensitiveRangeAndNullnessRefinementEliminatesDeadBranches() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(PathFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(PathFixture.class));
		assertThat(cn).isNotNull();
		ColdSpotVm vm = new ColdSpotVm(resolver);

		MethodNode rangeMethod = findMethod(cn, "narrowedRange", "(I)I");
		ExecutionResult rRange = vm.analyzeMethod(cn, rangeMethod);
		assertThat(rRange.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) rRange.returnValue()).value()).isEqualTo(1);
		int prunedRange = new DeadBranchEliminationPass().eliminate(cn, rangeMethod, rRange);
		assertThat(prunedRange).isGreaterThan(0);

		MethodNode nullMethod = findMethod(cn, "narrowedNullness", "(Ljava/lang/String;)I");
		ExecutionResult rNull = vm.analyzeMethod(cn, nullMethod);
		assertThat(rNull.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) rNull.returnValue()).value()).isEqualTo(7);
		int prunedNull = new DeadBranchEliminationPass().eliminate(cn, nullMethod, rNull);
		assertThat(prunedNull).isGreaterThan(0);

		verifyClass(cn);
	}

	@Test
	void domainFilteredSwitchesAndSingleTargetCollapse() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(PathFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(PathFixture.class));
		assertThat(cn).isNotNull();
		ColdSpotVm vm = new ColdSpotVm(resolver);

		MethodNode tsMethod = findMethod(cn, "tableSwitchMasked", "(I)I");
		ExecutionResult rTs = vm.analyzeMethod(cn, tsMethod);
		assertThat(rTs.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) rTs.returnValue()).value()).isEqualTo(11);

		MethodNode lsMethod = findMethod(cn, "lookupSwitchSingleTarget", "(I)I");
		ExecutionResult rLs = vm.analyzeMethod(cn, lsMethod);
		assertThat(rLs.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) rLs.returnValue()).value()).isEqualTo(42);

		int pruned = new DeadBranchEliminationPass().eliminate(cn, lsMethod, rLs);
		assertThat(pruned).isGreaterThan(0);
		new StackCleanupPass().cleanup(lsMethod);

		for (AbstractInsnNode insn : lsMethod.instructions) {
			assertThat(insn).isNotInstanceOf(LookupSwitchInsnNode.class);
			assertThat(insn).isNotInstanceOf(TableSwitchInsnNode.class);
			if (insn instanceof LdcInsnNode ldc) {
				assertThat(ldc.cst).isNotEqualTo(-1);
			}
		}

		verifyClass(cn);
	}

	@Test
	void narrowsTheSelectorForEachIncomingSwitchEdge() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(PathFixture.class);
		ClassNode owner = resolver.resolve(Type.getInternalName(PathFixture.class));
		for (String name : List.of("sharedCase", "consecutiveCases")) {
			MethodNode method = findMethod(owner, name, "(I)I");
			var result = new ColdSpotVm(resolver).analyzeMethod(owner, method);
			assertThat(result.truncatedByBudget()).isFalse();
			assertThat(((ColdValue.ConcreteInt) result.returnValue()).value()).isEqualTo(42);
			assertThat(new DeadBranchEliminationPass().eliminate(owner, method, result)).isPositive();
			for (AbstractInsnNode node : method.instructions) {
				if (node instanceof JumpInsnNode jump) assertThat(jump.getOpcode()).isEqualTo(Opcodes.GOTO);
			}
		}
		verifyClass(owner);
	}

	@Test
	void bypassesGotoChainsAndRetainsInfiniteLoops() {
		MethodNode method = new MethodNode(Opcodes.ACC_STATIC, "chain", "()V", null, null);
		LabelNode a = new LabelNode(), b = new LabelNode(), c = new LabelNode(), end = new LabelNode();
		var code = method.instructions;
		code.add(new InsnNode(Opcodes.ICONST_0));
		code.add(new JumpInsnNode(Opcodes.IFEQ, a));
		code.add(new JumpInsnNode(Opcodes.GOTO, b));
		code.add(a);
		code.add(new JumpInsnNode(Opcodes.GOTO, b));
		code.add(b);
		code.add(new JumpInsnNode(Opcodes.GOTO, c));
		code.add(c);
		code.add(new JumpInsnNode(Opcodes.GOTO, end));
		code.add(end);
		code.add(new InsnNode(Opcodes.RETURN));
		method.maxStack = 1;
		var pass = new DeadBranchEliminationPass();
		var noEvidence = new LocalFlowAnalysis(java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
		assertThat(pass.eliminate(method, noEvidence)).isPositive();
		new StackCleanupPass().cleanup(method);
		for (AbstractInsnNode node : code) assertThat(node).isNotInstanceOf(JumpInsnNode.class);

		code.clear();
		code.add(a = new LabelNode());
		code.add(new JumpInsnNode(Opcodes.GOTO, b = new LabelNode()));
		code.add(b);
		code.add(new JumpInsnNode(Opcodes.GOTO, a));
		pass.eliminate(method, noEvidence);
		new StackCleanupPass().cleanup(method);
		assertThat(code.getLast().getOpcode()).isEqualTo(Opcodes.GOTO);
	}

	@Test
	void intAndLongDomainDivAndRemBounds() {
		IntDomain pos = IntDomain.of(0, 0, 0, 100);
		assertThat(pos.div(IntDomain.constant(10))).isEqualTo(IntDomain.of(0, 0, 0, 10));
		assertThat(pos.rem(IntDomain.constant(7))).isEqualTo(IntDomain.of(0, 0, 0, 6));

		IntDomain neg = IntDomain.of(0, 0, -50, -1);
		assertThat(neg.rem(IntDomain.constant(7))).isEqualTo(IntDomain.of(0, 0, -6, 0));

		LongDomain lPos = LongDomain.of(0L, 0L, 0L, 100L);
		assertThat(lPos.div(LongDomain.constant(10L))).isEqualTo(LongDomain.of(0L, 0L, 0L, 10L));
		assertThat(lPos.rem(LongDomain.constant(7L))).isEqualTo(LongDomain.of(0L, 0L, 0L, 6L));
	}

	@Test
	void foldsBase64StringBufferStandardCharsetsAndInvokespecial() throws IOException {
		MapClassResolver resolver = new MapClassResolver().addClass(CrossBranchAndShimsFixture.class);
		ClassNode cn = resolver.resolve(Type.getInternalName(CrossBranchAndShimsFixture.class));
		assertThat(cn).isNotNull();
		ColdSpotVm vm = new ColdSpotVm(resolver);

		MethodNode sameStr = findMethod(cn, "sameStringAcrossBranches", "(I)Ljava/lang/String;");
		ExecutionResult r1 = vm.analyzeMethod(cn, sameStr);
		assertThat(r1.truncatedByBudget()).isFalse();
		int folded1 = new ConstantFoldingPass().fold(cn, sameStr, r1);
		assertThat(folded1).isEqualTo(2);
		new StackCleanupPass().cleanup(sameStr);

		boolean hasHelloLdc = false;
		for (AbstractInsnNode insn : sameStr.instructions) {
			if (insn instanceof LdcInsnNode ldc && "hello".equals(ldc.cst)) {
				hasHelloLdc = true;
			}
		}
		assertThat(hasHelloLdc).isTrue();

		MethodNode privHelper = findMethod(cn, "callPrivateInstanceHelper", "()Ljava/lang/String;");
		ExecutionResult r2 = vm.analyzeMethod(cn, privHelper);
		assertThat(r2.truncatedByBudget()).isFalse();
		int folded2 = new ConstantFoldingPass().fold(cn, privHelper, r2);
		assertThat(folded2).isEqualTo(1);
		new StackCleanupPass().cleanup(privHelper);

		boolean hasVal42Ldc = false;
		for (AbstractInsnNode insn : privHelper.instructions) {
			if (insn instanceof LdcInsnNode ldc && "val=42".equals(ldc.cst)) {
				hasVal42Ldc = true;
			}
		}
		assertThat(hasVal42Ldc).isTrue();

		verifyClass(cn);
	}

	private static MethodNode findMethod(ClassNode cn, String name, String desc) {
		return cn.methods.stream()
				.filter(m -> m.name.equals(name) && m.desc.equals(desc))
				.findFirst()
				.orElseThrow();
	}

	private static void verifyClass(ClassNode cn) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		cn.accept(cw);
		byte[] bytes = cw.toByteArray();
		StringWriter sw = new StringWriter();
		CheckClassAdapter.verify(new org.objectweb.asm.ClassReader(bytes), false, new PrintWriter(sw));
		assertThat(sw.toString()).isEmpty();
	}
}
