package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.vm.BranchOutcome;
import software.coley.coldspot.vm.ExecutionResult;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sound dead-branch elimination pass driven by ColdSpot {@link BranchOutcome}s
 * followed by CFG reachability pruning.
 */
public final class DeadBranchEliminationPass {
	/**
	 * Rewrites proven-constant conditional jumps and removes unreachable instructions
	 * and dead try-catch blocks from {@code method}.
	 *
	 * @param owner
	 * 		Owning class.
	 * @param method
	 * 		Target method to simplify in place.
	 * @param result
	 * 		Execution result for {@code method}.
	 *
	 * @return Total number of simplified branches and removed unreachable instructions.
	 */
	public int eliminate(@Nonnull ClassNode owner, @Nonnull MethodNode method, @Nonnull ExecutionResult result) {
		if (result.truncatedByBudget()) {
			return 0;
		}
		InsnList insns = method.instructions;
		if (insns.size() == 0) {
			return 0;
		}

		List<BranchRewrite> rewrites = new ArrayList<>();
		List<SwitchRewrite> switchRewrites = new ArrayList<>();
		for (int i = 0; i < insns.size(); i++) {
			AbstractInsnNode insn = insns.get(i);
			if (insn instanceof JumpInsnNode ji && !result.branchOutcomes().isEmpty()) {
				int pops = poppedOperandsForConditionalJump(ji.getOpcode());
				if (pops == 0) {
					continue;
				}
				InstructionSite site = new InstructionSite(owner.name, method.name, method.desc, i);
				BranchOutcome outcome = result.branchOutcomes().get(site);
				if (outcome == BranchOutcome.ALWAYS_TAKEN || outcome == BranchOutcome.ALWAYS_FALLTHROUGH) {
					rewrites.add(new BranchRewrite(ji, outcome, pops));
				}
			} else if ((insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode)
					&& !result.switchTargets().isEmpty()) {
				InstructionSite site = new InstructionSite(owner.name, method.name, method.desc, i);
				Set<LabelNode> targets = result.switchTargets().get(site);
				if (targets != null && targets.size() == 1) {
					switchRewrites.add(new SwitchRewrite(insn, targets.iterator().next()));
				}
			}
		}

		int changes = 0;
		for (BranchRewrite rw : rewrites) {
			for (int p = 0; p < rw.pops; p++) {
				insns.insertBefore(rw.jump, new InsnNode(Opcodes.POP));
			}
			if (rw.outcome == BranchOutcome.ALWAYS_TAKEN) {
				insns.insertBefore(rw.jump, new JumpInsnNode(Opcodes.GOTO, rw.jump.label));
			}
			insns.remove(rw.jump);
			changes++;
		}
		for (SwitchRewrite sw : switchRewrites) {
			insns.insertBefore(sw.switchInsn, new InsnNode(Opcodes.POP));
			insns.insertBefore(sw.switchInsn, new JumpInsnNode(Opcodes.GOTO, sw.target));
			insns.remove(sw.switchInsn);
			changes++;
		}

		changes += pruneUnreachable(method);
		return changes;
	}

	private static int pruneUnreachable(@Nonnull MethodNode method) {
		InsnList insns = method.instructions;
		int size = insns.size();
		if (size == 0) {
			return 0;
		}
		Map<LabelNode, Integer> labelIndex = new HashMap<>();
		for (int i = 0; i < size; i++) {
			if (insns.get(i) instanceof LabelNode label) {
				labelIndex.put(label, i);
			}
		}

		boolean[] reachable = new boolean[size];
		int[] pending = new int[size];
		int head = 0;
		int tail = enqueue(0, reachable, pending, 0);
		while (head < tail) {
			while (head < tail) {
				int index = pending[head++];
				AbstractInsnNode insn = insns.get(index);
				switch (insn.getOpcode()) {
					case Opcodes.GOTO ->
							tail = enqueue(labelIndex.get(((JumpInsnNode) insn).label), reachable, pending, tail);
					case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN,
							Opcodes.ARETURN, Opcodes.RETURN, Opcodes.ATHROW, Opcodes.RET -> {
						// Terminates linear flow.
					}
					case Opcodes.TABLESWITCH -> {
						TableSwitchInsnNode ts = (TableSwitchInsnNode) insn;
						for (LabelNode label : ts.labels) {
							tail = enqueue(labelIndex.get(label), reachable, pending, tail);
						}
						tail = enqueue(labelIndex.get(ts.dflt), reachable, pending, tail);
					}
					case Opcodes.LOOKUPSWITCH -> {
						LookupSwitchInsnNode ls = (LookupSwitchInsnNode) insn;
						for (LabelNode label : ls.labels) {
							tail = enqueue(labelIndex.get(label), reachable, pending, tail);
						}
						tail = enqueue(labelIndex.get(ls.dflt), reachable, pending, tail);
					}
					default -> {
						if (insn instanceof JumpInsnNode ji) {
							tail = enqueue(labelIndex.get(ji.label), reachable, pending, tail);
						}
						if (index + 1 < size) {
							tail = enqueue(index + 1, reachable, pending, tail);
						}
					}
				}
			}

			// Newly reached exception handlers can in turn reach other protected regions.
			for (TryCatchBlockNode tcb : method.tryCatchBlocks) {
				int start = labelIndex.get(tcb.start);
				int end = labelIndex.get(tcb.end);
				int handler = labelIndex.get(tcb.handler);
				if (!reachable[handler] && hasReachableInsn(reachable, insns, start, end)) {
					tail = enqueue(handler, reachable, pending, tail);
				}
			}
		}

		// Check protected regions before deleting instructions so the reachability indices still match.
		Iterator<TryCatchBlockNode> tcbIt = method.tryCatchBlocks.iterator();
		while (tcbIt.hasNext()) {
			TryCatchBlockNode tcb = tcbIt.next();
			int start = labelIndex.get(tcb.start);
			int end = labelIndex.get(tcb.end);
			if (!hasReachableInsn(reachable, insns, start, end)) {
				tcbIt.remove();
			}
		}

		int removed = 0;
		int index = 0;
		for (AbstractInsnNode insn = insns.getFirst(); insn != null; index++) {
			AbstractInsnNode next = insn.getNext();
			if (!reachable[index] && insn.getOpcode() >= 0) {
				insns.remove(insn);
				removed++;
			}
			insn = next;
		}
		return removed;
	}

	private static int enqueue(int index, boolean[] reachable, int[] pending, int tail) {
		if (!reachable[index]) {
			reachable[index] = true;
			pending[tail++] = index;
		}
		return tail;
	}

	private static boolean hasReachableInsn(
			@Nonnull boolean[] reachable,
			@Nonnull InsnList insns,
			int start,
			int end
	) {
		for (int i = start; i < end && i < reachable.length; i++) {
			if (reachable[i] && insns.get(i).getOpcode() >= 0) {
				return true;
			}
		}
		return false;
	}

	private static int poppedOperandsForConditionalJump(int opcode) {
		return switch (opcode) {
			case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE,
					Opcodes.IFGT, Opcodes.IFLE, Opcodes.IFNULL, Opcodes.IFNONNULL -> 1;
			case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
					Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> 2;
			default -> 0;
		};
	}

	private record BranchRewrite(@Nonnull JumpInsnNode jump, @Nonnull BranchOutcome outcome, int pops) {
	}

	private record SwitchRewrite(@Nonnull AbstractInsnNode switchInsn, @Nonnull LabelNode target) {
	}
}
