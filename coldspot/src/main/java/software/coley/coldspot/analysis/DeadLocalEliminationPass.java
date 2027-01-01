package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/**
 * Backward local liveness. A dead store still consumes its operand: cleanup may then remove
 * a non-throwing expression, while calls, class initialization and possible exceptions survive.
 */
public final class DeadLocalEliminationPass {
	public int eliminate(@Nonnull MethodNode method) {
		return eliminate(method, null);
	}

	/**
	 * Optionally records loads after which the local is dead on every successor, including
	 * exception handlers. A caller can use this to reconnect spilled values within a block.
	 * No loads are reported if the analysis exceeds its budget.
	 */
	public int eliminate(@Nonnull MethodNode method, @Nullable Set<VarInsnNode> lastReads) {
		InsnList code = method.instructions;
		boolean stores = false;
		for (AbstractInsnNode insn : code) {
			int op = insn.getOpcode();
			if (op == JSR || op == RET) return 0; // subroutines share their callers' locals
			stores |= op == IINC || (op >= ISTORE && op <= ASTORE);
		}
		if (!stores) return 0;

		List<Block> blocks = new ArrayList<>();
		Map<LabelNode, Block> labels = new HashMap<>();
		Block block = null;
		int index = 0;
		for (AbstractInsnNode insn : code) {
			if (block == null || insn instanceof LabelNode) {
				block = new Block(index, blocks.size());
				blocks.add(block);
			}
			if (insn instanceof LabelNode label) labels.put(label, block);
			block.end = ++index;
			int op = insn.getOpcode();
			if (insn instanceof JumpInsnNode || op == TABLESWITCH || op == LOOKUPSWITCH || terminal(op)) block = null;
		}
		if ((long) blocks.size() * method.maxLocals > 64_000_000L) return 0;
		AbstractInsnNode[] nodes = code.toArray();
		for (Block current : blocks) {
			AbstractInsnNode last = nodes[current.end - 1];
			if (last instanceof JumpInsnNode jump) current.edge(labels.get(jump.label));
			if (last instanceof TableSwitchInsnNode table) {
				current.edge(labels.get(table.dflt));
				for (LabelNode label : table.labels) current.edge(labels.get(label));
			} else if (last instanceof LookupSwitchInsnNode lookup) {
				current.edge(labels.get(lookup.dflt));
				for (LabelNode label : lookup.labels) current.edge(labels.get(label));
			} else if (!terminal(last.getOpcode()) && current.number + 1 < blocks.size()) {
				current.edge(blocks.get(current.number + 1));
			}
		}
		long edges = 0;
		for (TryCatchBlockNode handler : method.tryCatchBlocks) {
			int start = labels.get(handler.start).number;
			int end = labels.get(handler.end).number;
			if ((edges += end - start) > 1_000_000) return 0;
			Block target = labels.get(handler.handler);
			for (int i = start; i < end; i++) {
				blocks.get(i).handlers.add(target);
				target.predecessors.add(blocks.get(i));
			}
		}

		ArrayDeque<Block> work = new ArrayDeque<>(blocks);
		long remaining = 4_000_000;
		while (!work.isEmpty()) {
			Block current = work.removeLast();
			current.queued = false;
			if ((remaining -= current.end - current.start + current.successors.size() + current.handlers.size()) < 0) return 0;
			BitSet live = current.liveOut();
			backwards(method, nodes, current, live, false, null);
			if (!live.equals(current.liveIn)) {
				current.liveIn = live;
				for (Block predecessor : current.predecessors) {
					if (!predecessor.queued) {
						predecessor.queued = true;
						work.addFirst(predecessor);
					}
				}
			}
		}

		int changes = 0;
		for (Block current : blocks) changes += backwards(method, nodes, current, current.liveOut(), true, lastReads);
		return changes;
	}

	private static int backwards(MethodNode method, AbstractInsnNode[] nodes, Block block, BitSet live,
	                             boolean rewrite, @Nullable Set<VarInsnNode> lastReads) {
		BitSet protectedLocals = new BitSet();
		for (Block handler : block.handlers) protectedLocals.or(handler.liveIn);
		int changes = 0;
		for (int i = block.end - 1; i >= block.start; i--) {
			AbstractInsnNode insn = nodes[i];
			int op = insn.getOpcode();
			if (insn instanceof VarInsnNode var) {
				int slot = var.var;
				int width = op == LSTORE || op == DSTORE || op == LLOAD || op == DLOAD ? 2 : 1;
				if (op >= ISTORE && op <= ASTORE) {
					if (rewrite && !live.get(slot) && (width == 1 || !live.get(slot + 1))) {
						method.instructions.set(insn, new InsnNode(width == 2 ? POP2 : POP));
						changes++;
					}
					live.clear(slot, slot + width);
				} else {
					if (lastReads != null && !live.get(slot) && !protectedLocals.get(slot) &&
							(width == 1 || (!live.get(slot + 1) && !protectedLocals.get(slot + 1))))
						lastReads.add(var);
					live.set(slot, slot + width);
				}
			} else if (insn instanceof IincInsnNode increment) {
				if (rewrite && !live.get(increment.var)) {
					method.instructions.set(insn, new InsnNode(NOP));
					changes++;
				}
			} else if (insn instanceof FrameNode frame) {
				// Stack maps are contracts at the block entry. Preserve stores required by emitted frames
				// even when the corresponding values are never read by an instruction.
				if (frame.type == F_NEW || frame.type == F_FULL) {
					int slot = 0;
					if (frame.local != null) for (Object type : frame.local) {
						int width = LONG.equals(type) || DOUBLE.equals(type) ? 2 : 1;
						if (!TOP.equals(type)) live.set(slot, slot + width);
						slot += width;
					}
				} else live.set(0, method.maxLocals);
			}
			live.or(protectedLocals);
		}
		return changes;
	}

	private static boolean terminal(int op) {
		return op == GOTO || op == ATHROW || (op >= IRETURN && op <= RETURN);
	}

	private static final class Block {
		final int start;
		final int number;
		final List<Block> predecessors = new ArrayList<>();
		final List<Block> successors = new ArrayList<>();
		final List<Block> handlers = new ArrayList<>();
		int end;
		boolean queued = true;
		BitSet liveIn = new BitSet();

		Block(int start, int number) {
			this.start = start;
			this.number = number;
		}

		void edge(Block target) {
			successors.add(target);
			target.predecessors.add(this);
		}

		BitSet liveOut() {
			BitSet live = new BitSet();
			for (Block successor : successors) live.or(successor.liveIn);
			return live;
		}
	}
}
