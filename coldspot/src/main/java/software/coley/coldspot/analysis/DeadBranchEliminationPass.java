package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.vm.BranchOutcome;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.LocalFlowAnalysis;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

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
		Function<AbstractInsnNode, InstructionSite> site = node ->
				new InstructionSite(owner.name, method.name, method.desc, method.instructions.indexOf(node));
		return eliminate(method, jump -> result.branchOutcomes().get(site.apply(jump)),
				node -> result.switchTargets().get(site.apply(node)));
	}

	/** Use independent fixed-point facts when path enumeration cannot cover all paths. */
	public int eliminate(@Nonnull MethodNode method, @Nonnull LocalFlowAnalysis flow) {
		return eliminate(method, flow.branches()::get, flow.switches()::get);
	}

	private static int eliminate(MethodNode method, Function<JumpInsnNode, BranchOutcome> branchFacts,
	                             Function<AbstractInsnNode, Set<LabelNode>> switchFacts) {
		InsnList insns = method.instructions;
		if (insns.size() == 0) return 0;
		List<BranchRewrite> rewrites = new ArrayList<>();
		List<SwitchRewrite> switchRewrites = new ArrayList<>();
		for (AbstractInsnNode insn : insns) {
			if (insn instanceof JumpInsnNode ji) {
				int pops = poppedOperandsForConditionalJump(ji.getOpcode());
				if (pops == 0) continue;
				BranchOutcome outcome = branchFacts.apply(ji);
				if (outcome == BranchOutcome.ALWAYS_TAKEN || outcome == BranchOutcome.ALWAYS_FALLTHROUGH)
					rewrites.add(new BranchRewrite(ji, outcome, pops));
			} else if (insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode) {
				Set<LabelNode> targets = switchFacts.apply(insn);
				if (targets != null && !targets.isEmpty()) switchRewrites.add(new SwitchRewrite(insn, targets));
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
			if (sw.targets.size() == 1) {
				insns.insertBefore(sw.switchInsn, new InsnNode(Opcodes.POP));
				insns.set(sw.switchInsn, new JumpInsnNode(Opcodes.GOTO, sw.targets.iterator().next()));
				changes++;
			} else if (reduceSwitch(insns, sw.switchInsn, sw.targets)) {
				changes++;
			}
		}
		return changes + simplifyTransfers(insns) + pruneUnreachable(method);
	}

	// A jump through a chain of gotos can bypass the intermediate blocks completely. Resolve chains
	// once, including cycles, and preserve the operand evaluation of branches with identical exits.
	private static int simplifyTransfers(InsnList code) {
		Map<LabelNode, LabelNode> forward = new HashMap<>();
		AbstractInsnNode next = null;
		for (AbstractInsnNode node = code.getLast(); node != null; node = node.getPrevious()) {
			int op = node.getOpcode();
			if (op == Opcodes.JSR || op == Opcodes.RET) return 0;
			if (node instanceof LabelNode label && next instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO)
				forward.put(label, jump.label);
			if (op > Opcodes.NOP) next = node;
		}
		Map<LabelNode, LabelNode> destinations = new HashMap<>();
		for (LabelNode start : forward.keySet()) {
			if (destinations.containsKey(start)) continue;
			LabelNode end = start;
			// Mark each visited label provisionally. Revisiting one picks it as the loop entry.
			while (forward.containsKey(end) && destinations.putIfAbsent(end, end) == null) end = forward.get(end);
			end = destinations.getOrDefault(end, end);
			while (start != end && destinations.get(start) == start) {
				destinations.put(start, end);
				start = forward.get(start);
			}
		}

		int changes = 0;
		for (AbstractInsnNode node = code.getFirst(); node != null; node = next) {
			next = node.getNext();
			if (node instanceof JumpInsnNode jump) {
				LabelNode end = destinations.getOrDefault(jump.label, jump.label);
				if (jump.label != end) {
					jump.label = end;
					changes++;
				}
				int pops = poppedOperandsForConditionalJump(jump.getOpcode());
				if (pops != 0 && fallsThroughTo(next, end, destinations)) {
					code.set(jump, new InsnNode(pops == 2 ? Opcodes.POP2 : Opcodes.POP));
					changes++;
				}
			} else if (node instanceof TableSwitchInsnNode || node instanceof LookupSwitchInsnNode) {
				List<LabelNode> labels;
				LabelNode original;
				if (node instanceof TableSwitchInsnNode table) {
					labels = table.labels;
					original = table.dflt;
					table.dflt = destinations.getOrDefault(original, original);
				} else {
					LookupSwitchInsnNode lookup = (LookupSwitchInsnNode) node;
					labels = lookup.labels;
					original = lookup.dflt;
					lookup.dflt = destinations.getOrDefault(original, original);
				}
				LabelNode fallback = destinations.getOrDefault(original, original);
				boolean singleExit = true;
				boolean changed = original != fallback;
				for (int i = 0; i < labels.size(); i++) {
					LabelNode label = labels.get(i);
					LabelNode end = destinations.getOrDefault(label, label);
					if (label != end) {
						labels.set(i, end);
						changed = true;
					}
					singleExit &= end == fallback;
				}
				if (singleExit) {
					code.insertBefore(node, new InsnNode(Opcodes.POP));
					code.set(node, new JumpInsnNode(Opcodes.GOTO, fallback));
					changed = true;
				}
				if (changed) changes++;
			}
		}
		return changes;
	}

	private static boolean fallsThroughTo(AbstractInsnNode node, LabelNode target, Map<LabelNode, LabelNode> destinations) {
		for (; node != null; node = node.getNext()) {
			if (node == target) return true;
			if (node.getOpcode() > Opcodes.NOP) return node instanceof JumpInsnNode jump && jump.getOpcode() == Opcodes.GOTO
					&& destinations.getOrDefault(jump.label, jump.label) == target;
		}
		return false;
	}

	// Default must always be a valid target, even when the domain excludes it. Prefer an existing
	// feasible arm. Keep all keys for a shared label unless that label is now the default.
	private static boolean reduceSwitch(InsnList insns, AbstractInsnNode node, Set<LabelNode> targets) {
		TableSwitchInsnNode table = node instanceof TableSwitchInsnNode t ? t : null;
		LookupSwitchInsnNode lookup = table == null ? (LookupSwitchInsnNode) node : null;
		LabelNode original = table != null ? table.dflt : lookup.dflt;
		List<LabelNode> labels = table != null ? table.labels : lookup.labels;
		LabelNode fallback = targets.contains(original) ? original : targets.iterator().next();
		boolean changed = fallback != original;
		int[] keys = new int[labels.size()];
		LabelNode[] kept = new LabelNode[labels.size()];
		int count = 0;
		for (int i = 0; i < labels.size(); i++) {
			LabelNode label = labels.get(i);
			if (!targets.contains(label)) {
				changed = true;
			} else if (label != fallback) {
				keys[count] = table != null ? table.min + i : lookup.keys.get(i);
				kept[count++] = label;
			}
		}
		if (!changed || count == 0) return false;
		int low = keys[0], high = keys[count - 1];
		long span = (long) high - low + 1;
		if (span > 0 && span + 1 <= 2L * count) {
			LabelNode[] dense = new LabelNode[(int) span];
			Arrays.fill(dense, fallback);
			for (int i = 0; i < count; i++) dense[keys[i] - low] = kept[i];
			insns.set(node, new TableSwitchInsnNode(low, high, fallback, dense));
		} else {
			insns.set(node, new LookupSwitchInsnNode(fallback, Arrays.copyOf(keys, count), Arrays.copyOf(kept, count)));
		}
		return true;
	}

	/** Remove handlers whose protected instructions cannot throw, then prune their unreachable bodies. */
	public int pruneNonThrowingHandlers(@Nonnull MethodNode method) {
		int before = method.tryCatchBlocks.size();
		method.tryCatchBlocks.removeIf(block -> {
			for (AbstractInsnNode node = block.start; node != block.end; node = node.getNext()) {
				if (node == null || canThrow(node)) return false;
			}
			return true;
		});
		int removed = before - method.tryCatchBlocks.size();
		return removed == 0 ? 0 : removed + pruneUnreachable(method);
	}

	private static boolean canThrow(AbstractInsnNode node) {
		int op = node.getOpcode();
		if (op < 0) return false;
		if (node instanceof LdcInsnNode ldc) return !(ldc.cst instanceof Number);
		if (op <= Opcodes.ALOAD || (op >= Opcodes.ISTORE && op <= Opcodes.ASTORE)) return false;
		if (op >= Opcodes.POP && op <= Opcodes.LOOKUPSWITCH)
			return op == Opcodes.IDIV || op == Opcodes.LDIV || op == Opcodes.IREM || op == Opcodes.LREM;
		return op != Opcodes.IFNULL && op != Opcodes.IFNONNULL;
	}

	/** Structural reachability only, independent of any partial execution result. */
	public static int pruneUnreachable(@Nonnull MethodNode method) {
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
			if (!reachable[index] && !(insn instanceof LabelNode)) {
				// Retain range labels. Stale frames would otherwise describe a different instruction after compaction.
				insns.remove(insn);
				if (insn.getOpcode() >= 0) removed++;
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

	private record SwitchRewrite(@Nonnull AbstractInsnNode switchInsn, @Nonnull Set<LabelNode> targets) {
	}
}
