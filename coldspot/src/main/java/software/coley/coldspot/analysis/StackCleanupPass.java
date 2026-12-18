package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Sound intra-basic-block peephole cleanup pass that eliminates dead argument pushes,
 * redundant {@code POP}s, dead fresh array initializers, and fallthrough {@code GOTO}s
 * left behind by {@link ConstantFoldingPass} and {@link DeadBranchEliminationPass}.
 */
public final class StackCleanupPass {
	/**
	 * Iteratively simplifies dead stack operations in {@code method} until a fixed point.
	 *
	 * @param method
	 * 		Target method to clean up in place.
	 *
	 * @return Total number of instructions removed.
	 */
	public int cleanup(@Nonnull MethodNode method) {
		InsnList insns = method.instructions;
		int totalRemoved = DiscardedExpressionPass.remove(method);
		boolean changed;
		do {
			changed = false;
			for (int i = 0; i < insns.size(); i++) {
				AbstractInsnNode insn = insns.get(i);
				int op = insn.getOpcode();
				if (op < 0) {
					continue;
				}

				if (op == Opcodes.GOTO && isFallthroughGoto((JumpInsnNode) insn)) {
					insns.remove(insn);
					totalRemoved++;
					changed = true;
					break;
				}

				if (i + 1 < insns.size()) {
					AbstractInsnNode next = insns.get(i + 1);
					int nextOp = next.getOpcode();

					// 1. Dead single-slot push + POP
					if (nextOp == Opcodes.POP && isPureCat1Push(insn)) {
						insns.remove(insn);
						insns.remove(next);
						totalRemoved += 2;
						changed = true;
						break;
					}

					// 2. Dead double-slot push + POP2
					if (nextOp == Opcodes.POP2 && isPureCat2Push(insn)) {
						insns.remove(insn);
						insns.remove(next);
						totalRemoved += 2;
						changed = true;
						break;
					}

					// 3. DUP + POP
					if (op == Opcodes.DUP && nextOp == Opcodes.POP) {
						insns.remove(insn);
						insns.remove(next);
						totalRemoved += 2;
						changed = true;
						break;
					}

					// 4. Pure unary cat-1 op + POP -> POP
					if (nextOp == Opcodes.POP && isPureUnaryCat1(op)) {
						insns.remove(insn);
						totalRemoved++;
						changed = true;
						break;
					}

					// 5. Pure binary cat-1 op + POP -> POP, POP
					if (nextOp == Opcodes.POP && isPureBinaryCat1(op)) {
						insns.insertBefore(insn, new InsnNode(Opcodes.POP));
						insns.remove(insn);
						changed = true;
						break;
					}

					// 6. Dead fresh array initializer + POP
					if (isPureIntPush(insn) && (nextOp == Opcodes.NEWARRAY || nextOp == Opcodes.ANEWARRAY)) {
						int removed = tryRemoveDeadArrayInit(insns, i);
						if (removed > 0) {
							totalRemoved += removed;
							changed = true;
							break;
						}
					}
				}
			}
		} while (changed);
		return totalRemoved;
	}

	private static int tryRemoveDeadArrayInit(@Nonnull InsnList insns, int startIndex) {
		int idx = startIndex + 2;
		int size = insns.size();
		while (idx + 3 < size) {
			AbstractInsnNode d = insns.get(idx);
			AbstractInsnNode arrIdx = insns.get(idx + 1);
			AbstractInsnNode val = insns.get(idx + 2);
			AbstractInsnNode store = insns.get(idx + 3);
			if (d.getOpcode() == Opcodes.DUP
					&& isPureIntPush(arrIdx)
					&& isPureCat1Push(val)
					&& isCat1ArrayStore(store.getOpcode())) {
				idx += 4;
			} else {
				break;
			}
		}
		if (idx < size && insns.get(idx).getOpcode() == Opcodes.POP) {
			List<AbstractInsnNode> toRemove = new ArrayList<>(idx - startIndex + 1);
			for (int k = startIndex; k <= idx; k++) {
				toRemove.add(insns.get(k));
			}
			for (AbstractInsnNode node : toRemove) {
				insns.remove(node);
			}
			return toRemove.size();
		}
		return 0;
	}

	private static boolean isFallthroughGoto(@Nonnull JumpInsnNode jump) {
		AbstractInsnNode cur = jump.getNext();
		while (cur != null) {
			if (cur == jump.label) {
				return true;
			}
			if (cur.getOpcode() >= 0) {
				return false;
			}
			cur = cur.getNext();
		}
		return false;
	}

	private static boolean isPureCat1Push(@Nonnull AbstractInsnNode insn) {
		int op = insn.getOpcode();
		if (op == Opcodes.LDC) {
			Object cst = ((LdcInsnNode) insn).cst;
			return !(cst instanceof Long || cst instanceof Double);
		}
		return switch (op) {
			case Opcodes.ACONST_NULL,
					Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
					Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
					Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2,
					Opcodes.BIPUSH, Opcodes.SIPUSH,
					Opcodes.ILOAD, Opcodes.FLOAD, Opcodes.ALOAD -> true;
			default -> false;
		};
	}

	private static boolean isPureCat2Push(@Nonnull AbstractInsnNode insn) {
		int op = insn.getOpcode();
		if (op == Opcodes.LDC) {
			Object cst = ((LdcInsnNode) insn).cst;
			return cst instanceof Long || cst instanceof Double;
		}
		return switch (op) {
			case Opcodes.LCONST_0, Opcodes.LCONST_1,
					Opcodes.DCONST_0, Opcodes.DCONST_1,
					Opcodes.LLOAD, Opcodes.DLOAD -> true;
			default -> false;
		};
	}

	private static boolean isPureIntPush(@Nonnull AbstractInsnNode insn) {
		int op = insn.getOpcode();
		if (op == Opcodes.LDC) {
			return ((LdcInsnNode) insn).cst instanceof Integer;
		}
		return switch (op) {
			case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
					Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5,
					Opcodes.BIPUSH, Opcodes.SIPUSH,
					Opcodes.ILOAD -> true;
			default -> false;
		};
	}

	private static boolean isPureUnaryCat1(int op) {
		return switch (op) {
			case Opcodes.INEG, Opcodes.FNEG,
					Opcodes.I2B, Opcodes.I2C, Opcodes.I2S,
					Opcodes.I2F, Opcodes.F2I -> true;
			default -> false;
		};
	}

	private static boolean isPureBinaryCat1(int op) {
		return switch (op) {
			case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL,
					Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR,
					Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR,
					Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL,
					Opcodes.FDIV, Opcodes.FREM -> true;
			default -> false;
		};
	}

	private static boolean isCat1ArrayStore(int op) {
		return switch (op) {
			case Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE,
					Opcodes.IASTORE, Opcodes.FASTORE, Opcodes.AASTORE -> true;
			default -> false;
		};
	}
}
