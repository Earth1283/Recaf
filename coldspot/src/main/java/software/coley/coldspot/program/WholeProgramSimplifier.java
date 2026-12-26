package software.coley.coldspot.program;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.MethodSimplifier;
import software.coley.coldspot.analysis.StackCleanupPass;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;

import java.util.Collection;
import java.util.Set;
import java.util.function.Consumer;

/** Analyze the program once, then optimize one method at a time so large execution histories can be released. */
public final class WholeProgramSimplifier {
	public static final int DEFAULT_MAX_ITERATIONS = 4;

	public record WholeProgramStats(int staticFieldsFolded, int callsFolded, int branchesAndInsnsPruned,
	                                int deadMethodsRemoved, int deadFieldsRemoved, int computationsFolded,
	                                int methodsUsingFallback) {
		public WholeProgramStats(int fields, int calls, int pruned, int methodsRemoved, int fieldsRemoved) {
			this(fields, calls, pruned, methodsRemoved, fieldsRemoved, 0, 0);
		}
	}

	@Nonnull
	public WholeProgramStats simplify(@Nonnull Collection<ClassNode> programClasses, @Nonnull ClassResolver resolver,
	                                  @Nonnull ColdConfig config, @Nullable Set<MethodKey> explicitRoots, boolean removeDeadMembers) {
		return simplify(programClasses, resolver, config, explicitRoots, removeDeadMembers, DEFAULT_MAX_ITERATIONS);
	}

	@Nonnull
	public WholeProgramStats simplify(@Nonnull Collection<ClassNode> programClasses, @Nonnull ClassResolver resolver,
	                                  @Nonnull ColdConfig config, @Nullable Set<MethodKey> explicitRoots,
	                                  boolean removeDeadMembers, int maxIterations) {
		return simplify(programClasses, resolver, config, explicitRoots, removeDeadMembers, maxIterations, ignored -> {});
	}

	/** Reports modified classes so an archive writer can preserve all untouched entries byte-for-byte. */
	@Nonnull
	public WholeProgramStats simplify(@Nonnull Collection<ClassNode> programClasses, @Nonnull ClassResolver resolver,
	                                  @Nonnull ColdConfig config, @Nullable Set<MethodKey> explicitRoots,
	                                  boolean removeDeadMembers, int maxIterations, @Nonnull Consumer<ClassNode> onChange) {
		WholeProgramAnalyzer analyzer = new WholeProgramAnalyzer(resolver, config);
		WholeProgramResult program = analyzer.analyzeSummary(programClasses, explicitRoots, () -> false);
		MethodSimplifier simplifier = new MethodSimplifier(resolver, config, program);
		int fields = 0, calls = 0, pruned = 0, computations = 0, fallback = 0;
		for (ClassNode owner : programClasses) {
			boolean changed = false;
			for (MethodNode method : owner.methods) {
				MethodSimplifier.Changes changes = simplifier.simplify(owner, method, true, true, maxIterations, ignored -> {});
				fields += changes.fields();
				calls += changes.calls();
				pruned += changes.pruned();
				computations += changes.computations();
				if (changes.usedFallback()) fallback++;
				changed |= changes.changed();
			}
			if (changed) onChange.accept(owner);
		}

		int removedMethods = 0, removedFields = 0;
		if (removeDeadMembers) {
			// Rebuild the graph after folding. Never remove a member still referenced by retained bytecode.
			ProgramIndex index = new ProgramIndex(programClasses, explicitRoots, () -> false);
			Set<MethodKey> live = index.reachable();
			Set<FieldKey> dead = index.deadFields(live);
			for (ClassNode owner : programClasses) {
				int methodsBefore = owner.methods.size();
				owner.methods.removeIf(m -> !live.contains(new MethodKey(owner.name, m.name, m.desc)));
				int fieldsBefore = owner.fields.size();
				owner.fields.removeIf(f -> dead.contains(new FieldKey(owner.name, f.name, f.desc)));
				if (owner.fields.size() != fieldsBefore) removeInitializerWrites(owner, dead);
				if (methodsBefore != owner.methods.size() || fieldsBefore != owner.fields.size()) onChange.accept(owner);
				removedMethods += methodsBefore - owner.methods.size();
				removedFields += fieldsBefore - owner.fields.size();
			}
		}
		return new WholeProgramStats(fields, calls, pruned, removedMethods, removedFields, computations, fallback);
	}

	private static void removeInitializerWrites(ClassNode owner, Set<FieldKey> dead) {
		for (MethodNode method : owner.methods) {
			if (!method.name.equals("<clinit>")) continue;
			for (AbstractInsnNode node : method.instructions.toArray()) {
				if (node instanceof FieldInsnNode field && node.getOpcode() == Opcodes.PUTSTATIC &&
						dead.contains(new FieldKey(field.owner, field.name, field.desc)))
					method.instructions.set(node, new InsnNode(Type.getType(field.desc).getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
			}
			new StackCleanupPass().cleanup(method);
		}
	}
}
