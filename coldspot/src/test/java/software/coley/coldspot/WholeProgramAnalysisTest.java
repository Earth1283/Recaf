package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.util.CheckClassAdapter;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.program.MethodKey;
import software.coley.coldspot.program.WholeProgramAnalyzer;
import software.coley.coldspot.program.WholeProgramResult;
import software.coley.coldspot.program.WholeProgramSimplifier;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WholeProgramAnalysisTest {

	static class EntryClass {
		public static String run() {
			return HelperClass.dispatch(1, "secret");
		}
	}

	static class HelperClass {
		static String dispatch(int mode, String tag) {
			if (mode != 1) {
				return "DEAD_MODE";
			}
			return tag.toUpperCase();
		}
	}

	static class ConfigClass {
		static final int KEY;
		static final String TAG;
		static int mutableCounter = 10;

		static {
			KEY = (0x10 << 1) | 5; // 37
			TAG = new StringBuilder("v").append(2).toString();
		}
	}

	static class ConsumerClass {
		public static int readKey() {
			return ConfigClass.KEY;
		}

		public static String readTag() {
			return ConfigClass.TAG;
		}

		public static int bumpAndRead() {
			ConfigClass.mutableCounter = ConfigClass.mutableCounter + 1;
			return ConfigClass.mutableCounter;
		}
	}

	static class DeadElimEntry {
		public static String mainResult() {
			return DeadElimDecryptor.decode(0x11);
		}
	}

	static class DeadElimDecryptor {
		private static int UNUSED_KEY = 99;

		private static String decode(int k) {
			return new StringBuilder("ok-").append(k).toString();
		}

		private static int completelyUnused() {
			return UNUSED_KEY;
		}
	}

	static class ConflictingCallerA {
		public static int callA() {
			return ConflictingTarget.branchy(1);
		}
	}

	static class ConflictingCallerB {
		public static int callB() {
			return ConflictingTarget.branchy(2);
		}
	}

	static class ConflictingTarget {
		static int branchy(int mode) {
			if (mode == 1) {
				return 100;
			}
			return 200;
		}
	}

	static class Hop1 {
		public static int entry() {
			return Hop2.step(10);
		}
	}

	static class Hop2 {
		static int step(int x) {
			if (x < 0) {
				return -901;
			}
			return Hop3.step(x + 5);
		}
	}

	static class Hop3 {
		static int step(int y) {
			if (y != 15) {
				return -902;
			}
			return Hop4.step(y * 2);
		}
	}

	static class Hop4 {
		static int step(int z) {
			if (z != 30) {
				return -903;
			}
			return z + 12;
		}
	}

	@Test
	void summaryPreservesWholeProgramFactsAndSupportsCancellation() throws IOException {
		MapClassResolver resolver = new MapClassResolver()
				.addClass(EntryClass.class)
				.addClass(HelperClass.class)
				.addClass(ConfigClass.class)
				.addClass(ConsumerClass.class)
				.addClass(DeadElimDecryptor.class);
		List<ClassNode> classes = List.of(EntryClass.class, HelperClass.class, ConfigClass.class, ConsumerClass.class,
						DeadElimDecryptor.class)
				.stream().map(type -> resolver.resolve(Type.getInternalName(type))).toList();
		WholeProgramAnalyzer analyzer = new WholeProgramAnalyzer(resolver, ColdConfig.DEFAULT);
		WholeProgramResult full = analyzer.analyze(classes);
		WholeProgramResult summary = analyzer.analyzeSummary(classes, () -> false);

		assertThat(full.methodResults()).isNotEmpty();
		assertThat(summary.methodResults()).isEmpty();
		assertThat(summary.specializedArguments()).isEqualTo(full.specializedArguments()).isNotEmpty();
		assertThat(summary.constantStaticFields()).isEqualTo(full.constantStaticFields()).isNotEmpty();
		assertThat(summary.reachableMethods()).isEqualTo(full.reachableMethods());
		assertThat(summary.deadMethods()).isEqualTo(full.deadMethods()).isNotEmpty();
		assertThat(summary.deadStaticFields()).isEqualTo(full.deadStaticFields());
		assertThat(summary.truncatedMethods()).isEqualTo(full.truncatedMethods());

		AtomicInteger cancellationChecks = new AtomicInteger();
		assertThatThrownBy(() -> analyzer.analyzeSummary(classes,
				() -> cancellationChecks.incrementAndGet() > classes.size()))
				.isInstanceOf(CancellationException.class);
	}

	@Test
	void crossClassIpcpSpecializesCalleeAndEliminatesDeadBranch() throws IOException {
		MapClassResolver resolver = new MapClassResolver()
				.addClass(EntryClass.class)
				.addClass(HelperClass.class);
		ClassNode entry = resolver.resolve(Type.getInternalName(EntryClass.class));
		ClassNode helper = resolver.resolve(Type.getInternalName(HelperClass.class));
		assertThat(entry).isNotNull();
		assertThat(helper).isNotNull();

		WholeProgramSimplifier simplifier = new WholeProgramSimplifier();
		WholeProgramSimplifier.WholeProgramStats stats = simplifier.simplify(
				List.of(entry, helper), resolver, ColdConfig.DEFAULT, null, false);
		assertThat(stats.callsFolded() + stats.branchesAndInsnsPruned()).isGreaterThan(0);

		// HelperClass.dispatch should have lost "DEAD_MODE"
		MethodNode dispatch = findMethod(helper, "dispatch", "(ILjava/lang/String;)Ljava/lang/String;");
		for (AbstractInsnNode insn : dispatch.instructions) {
			if (insn instanceof LdcInsnNode ldc) {
				assertThat(ldc.cst).isNotEqualTo("DEAD_MODE");
			}
		}

		// EntryClass.run should fold to "SECRET"
		ExecutionResult postEntry = new ColdSpotVm(resolver).execute(entry, findMethod(entry, "run", "()Ljava/lang/String;"), List.of());
		assertThat(postEntry.constantStringAt(new software.coley.coldspot.value.InstructionSite(
				entry.name, "run", "()Ljava/lang/String;", 0))).isNull();
		assertThat(postEntry.returnValue()).isInstanceOf(ColdValue.ObjectRef.class);
		assertThat(hasLdc(findMethod(entry, "run", "()Ljava/lang/String;"), "SECRET")).isTrue();

		verifyClass(entry);
		verifyClass(helper);
	}

	@Test
	void squashesEffectivelyFinalClinitStaticFieldsWhilePreservingMutable() throws IOException {
		MapClassResolver resolver = new MapClassResolver()
				.addClass(ConfigClass.class)
				.addClass(ConsumerClass.class);
		ClassNode cfg = resolver.resolve(Type.getInternalName(ConfigClass.class));
		ClassNode consumer = resolver.resolve(Type.getInternalName(ConsumerClass.class));
		assertThat(cfg).isNotNull();
		assertThat(consumer).isNotNull();

		WholeProgramSimplifier simplifier = new WholeProgramSimplifier();
		WholeProgramSimplifier.WholeProgramStats stats = simplifier.simplify(
				List.of(cfg, consumer), resolver, ColdConfig.DEFAULT, null, false);
		assertThat(stats.staticFieldsFolded()).isEqualTo(2);

		MethodNode readKey = findMethod(consumer, "readKey", "()I");
		MethodNode readTag = findMethod(consumer, "readTag", "()Ljava/lang/String;");
		MethodNode bumpAndRead = findMethod(consumer, "bumpAndRead", "()I");

		assertThat(hasGetStatic(readKey)).isFalse();
		assertThat(hasGetStatic(readTag)).isFalse();
		assertThat(hasLdc(readTag, "v2")).isTrue();
		assertThat(hasGetStatic(bumpAndRead)).isTrue();

		verifyClass(cfg);
		verifyClass(consumer);
	}

	@Test
	void removesOrphanedDecryptorAndUnusedPrivateStaticFieldAfterSquashing() throws IOException {
		MapClassResolver resolver = new MapClassResolver()
				.addClass(DeadElimEntry.class)
				.addClass(DeadElimDecryptor.class);
		ClassNode entry = resolver.resolve(Type.getInternalName(DeadElimEntry.class));
		ClassNode decryptor = resolver.resolve(Type.getInternalName(DeadElimDecryptor.class));
		assertThat(entry).isNotNull();
		assertThat(decryptor).isNotNull();

		Set<MethodKey> roots = Set.of(new MethodKey(entry.name, "mainResult", "()Ljava/lang/String;"));
		WholeProgramSimplifier simplifier = new WholeProgramSimplifier();
		WholeProgramSimplifier.WholeProgramStats stats = simplifier.simplify(
				List.of(entry, decryptor), resolver, ColdConfig.DEFAULT, roots, true);

		assertThat(stats.callsFolded()).isGreaterThanOrEqualTo(1);
		assertThat(stats.deadMethodsRemoved()).isGreaterThanOrEqualTo(2);
		assertThat(stats.deadFieldsRemoved()).isEqualTo(1);
		assertThat(decryptor.methods.stream().noneMatch(m -> m.name.equals("decode"))).isTrue();
		assertThat(decryptor.methods.stream().noneMatch(m -> m.name.equals("completelyUnused"))).isTrue();
		assertThat(decryptor.fields.stream().noneMatch(f -> f.name.equals("UNUSED_KEY"))).isTrue();
		assertThat(hasLdc(findMethod(entry, "mainResult", "()Ljava/lang/String;"), "ok-17")).isTrue();

		verifyClass(entry);
		verifyClass(decryptor);
	}

	@Test
	void ipcpJoinsConflictingCallerArgumentsSoundly() throws IOException {
		MapClassResolver resolver = new MapClassResolver()
				.addClass(ConflictingCallerA.class)
				.addClass(ConflictingCallerB.class)
				.addClass(ConflictingTarget.class);
		ClassNode a = resolver.resolve(Type.getInternalName(ConflictingCallerA.class));
		ClassNode b = resolver.resolve(Type.getInternalName(ConflictingCallerB.class));
		ClassNode target = resolver.resolve(Type.getInternalName(ConflictingTarget.class));
		assertThat(a).isNotNull();
		assertThat(b).isNotNull();
		assertThat(target).isNotNull();

		WholeProgramAnalyzer analyzer = new WholeProgramAnalyzer(resolver, ColdConfig.DEFAULT);
		WholeProgramResult res = analyzer.analyze(List.of(a, b, target));

		MethodKey targetKey = new MethodKey(target.name, "branchy", "(I)I");
		assertThat(res.specializedArguments()).containsKey(targetKey);
		ColdValue arg0 = res.specializedArguments().get(targetKey).values().get(0);
		assertThat(arg0).isInstanceOf(ColdValue.AbstractInt.class);
		ColdValue.AbstractInt ai = (ColdValue.AbstractInt) arg0;
		assertThat(ai.domain().min()).isEqualTo(1);
		assertThat(ai.domain().max()).isEqualTo(2);

		// Neither branch in branchy should be pruned!
		ExecutionResult targetExec = res.methodResults().get(targetKey);
		assertThat(targetExec.returnValue()).isInstanceOf(ColdValue.AbstractInt.class);
	}

	@Test
	void cascadesIpcpAndFoldingAcrossFourHopChain() throws IOException {
		MapClassResolver resolver = new MapClassResolver()
				.addClass(Hop1.class)
				.addClass(Hop2.class)
				.addClass(Hop3.class)
				.addClass(Hop4.class);
		ClassNode h1 = resolver.resolve(Type.getInternalName(Hop1.class));
		ClassNode h2 = resolver.resolve(Type.getInternalName(Hop2.class));
		ClassNode h3 = resolver.resolve(Type.getInternalName(Hop3.class));
		ClassNode h4 = resolver.resolve(Type.getInternalName(Hop4.class));
		assertThat(h1).isNotNull();
		assertThat(h2).isNotNull();
		assertThat(h3).isNotNull();
		assertThat(h4).isNotNull();

		WholeProgramSimplifier simplifier = new WholeProgramSimplifier();
		WholeProgramSimplifier.WholeProgramStats stats = simplifier.simplify(
				List.of(h1, h2, h3, h4), resolver, ColdConfig.DEFAULT, null, false);
		assertThat(stats.callsFolded()).isGreaterThanOrEqualTo(1);
		assertThat(stats.branchesAndInsnsPruned()).isGreaterThan(0);

		ExecutionResult r1 = new ColdSpotVm(resolver).execute(h1, findMethod(h1, "entry", "()I"), List.of());
		assertThat(r1.returnValue()).isInstanceOf(ColdValue.ConcreteInt.class);
		assertThat(((ColdValue.ConcreteInt) r1.returnValue()).value()).isEqualTo(42);

		verifyClass(h1);
		verifyClass(h2);
		verifyClass(h3);
		verifyClass(h4);
	}

	private static MethodNode findMethod(ClassNode cn, String name, String desc) {
		return cn.methods.stream()
				.filter(m -> m.name.equals(name) && m.desc.equals(desc))
				.findFirst()
				.orElseThrow();
	}

	private static boolean hasGetStatic(MethodNode mn) {
		for (AbstractInsnNode insn : mn.instructions) {
			if (insn instanceof FieldInsnNode fi && fi.getOpcode() == org.objectweb.asm.Opcodes.GETSTATIC) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasLdc(MethodNode mn, Object cst) {
		for (AbstractInsnNode insn : mn.instructions) {
			if (insn instanceof LdcInsnNode ldc && cst.equals(ldc.cst)) {
				return true;
			}
		}
		return false;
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
