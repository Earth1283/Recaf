package software.coley.recaf.services.decompile;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.commons.CodeSizeEvaluator;
import software.coley.recaf.RecafConstants;
import software.coley.recaf.info.JvmClassInfo;

import java.util.HashSet;
import java.util.Set;

/**
 * Estimates when optional reconstruction of JVM bytecode is too expensive. This keeps the first source result
 * available without running the decompilers on extra threads or relying on their interruption behavior.
 */
public final class DecompilationRetryBudget {
	// Large methods can spend minutes in a second decompiler's control-flow passes.
	private static final int MAX_RETRY_METHOD_BYTES = 12_000;
	// CFR's internal recovery repeats expensive SSA analysis on large methods with many loop edges.
	private static final int LARGE_METHOD_BYTES = 4 * 1024;
	private static final int MANY_BACKWARD_JUMPS = 64;
	private final boolean allowsWholeClassRetry;
	private final boolean allowsCfrMethodRecovery;

	private DecompilationRetryBudget(boolean allowsWholeClassRetry, boolean allowsCfrMethodRecovery) {
		this.allowsWholeClassRetry = allowsWholeClassRetry;
		this.allowsCfrMethodRecovery = allowsCfrMethodRecovery;
	}

	/**
	 * @param info
	 * 		Class being decompiled.
	 *
	 * @return Whether to try another whole-class pass when partial source is already available.
	 */
	public static boolean allowsRetry(@Nonnull JvmClassInfo info) {
		return inspect(info).allowsWholeClassRetry();
	}

	/**
	 * @param info
	 * 		Class being decompiled.
	 *
	 * @return Retry budget estimated from its method bodies.
	 */
	@Nonnull
	public static DecompilationRetryBudget inspect(@Nonnull JvmClassInfo info) {
		if (info.getBytecode().length < LARGE_METHOD_BYTES)
			return new DecompilationRetryBudget(true, true);
		var visitor = new ClassVisitor(RecafConstants.getAsmVersion()) {
			private boolean oversizedMethod;
			private boolean largeMethodWithManyBackwardJumps;

			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
				return new CodeSizeEvaluator(null) {
					private final Set<Label> visitedLabels = new HashSet<>();
					private int backwardJumps;

					@Override
					public void visitLabel(Label label) {
						visitedLabels.add(label);
					}

					@Override
					public void visitJumpInsn(int opcode, Label label) {
						if (visitedLabels.contains(label))
							backwardJumps++;
						super.visitJumpInsn(opcode, label);
					}

					@Override
					public void visitEnd() {
						int methodBytes = getMinSize();
						oversizedMethod |= methodBytes > MAX_RETRY_METHOD_BYTES;
						largeMethodWithManyBackwardJumps |= methodBytes >= LARGE_METHOD_BYTES && backwardJumps >= MANY_BACKWARD_JUMPS;
					}
				};
			}
		};
		try {
			info.getClassReader().accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
			return new DecompilationRetryBudget(!visitor.oversizedMethod, !visitor.largeMethodWithManyBackwardJumps);
		} catch (IllegalArgumentException | IndexOutOfBoundsException ex) {
			// CFR can still attempt its ordinary recovery if ASM cannot inspect the bytecode.
			return new DecompilationRetryBudget(false, true);
		}
	}

	/** @return Whether to try another whole-class pass when partial source is already available. */
	public boolean allowsWholeClassRetry() {
		return allowsWholeClassRetry;
	}

	/** @return Whether to allow CFR's built-in method recovery by default. */
	public boolean allowsCfrMethodRecovery() {
		return allowsCfrMethodRecovery;
	}
}
