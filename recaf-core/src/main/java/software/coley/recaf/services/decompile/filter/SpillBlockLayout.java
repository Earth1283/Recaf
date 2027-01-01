package software.coley.recaf.services.decompile.filter;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.collect.primitive.Int2ObjectMap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;

import static org.objectweb.asm.Opcodes.*;

/** Places shuffled basic blocks in reverse postorder before reconnecting spilled expressions. */
final class SpillBlockLayout {
	private SpillBlockLayout() {}

	static void restore(MethodNode method) {
		var code = method.instructions;
		int size = code.size();
		if (method.visibleLocalVariableAnnotations != null || method.invisibleLocalVariableAnnotations != null ||
				size * (long) method.tryCatchBlocks.size() > 1_000_000) return;
		// Preserve whole-method parameter names. Leave scoped debug information in its original layout.
		for (var local : method.localVariables)
			if (AsmInsnUtil.getPreviousInsn(local.start) != null || AsmInsnUtil.getNextInsn(local.end) != null) return;
		int jumps = 0;
		for (var insn : code) {
			if (insn instanceof LineNumberNode) return;
			if (insn.getOpcode() == GOTO) jumps++;
		}
		if (jumps < 2 && method.tryCatchBlocks.size() < 2) return;
		var edges = new Int2ObjectMap<List<Integer>>(size);
		AsmInsnUtil.populateSuccessors(method, edges, AsmInsnUtil.ExceptionFlow.NONE);
		for (var block : method.tryCatchBlocks) {
			if (block.visibleTypeAnnotations != null || block.invisibleTypeAnnotations != null) return;
			edges.get(code.indexOf(block.start)).addFirst(code.indexOf(block.handler));
		}
		var original = code.toArray();
		int[] order = reversePostorder(edges, original);
		if (order == null) return;
		// Materialize any implicit edge that would no longer fall through.
		LabelNode[] labels = new LabelNode[size + 1];
		for (int i = 0; i < size; i++) {
			int index = order[i];
			if (index + 1 < size && (i + 1 == size || order[i + 1] != index + 1) &&
					!AsmInsnUtil.isTerminalOrAlwaysTakeFlowControl(original[index].getOpcode()))
				labels[index + 1] = new LabelNode();
		}
		var handlers = remapHandlers(method, original, order, labels);
		if (handlers.size() > 4096) return;
		if (!method.localVariables.isEmpty()) {
			for (var local : method.localVariables) {
				local.start = label(labels, 0);
				local.end = label(labels, size);
			}
		}
		var result = new InsnList();
		for (int i = 0; i < size; i++) {
			int index = order[i];
			var insn = original[index];
			int next = i + 1 < size ? order[i + 1] : -1;
			if (labels[index] != null) result.add(labels[index]);
			if (insn instanceof JumpInsnNode jump && jump.getOpcode() == GOTO && next >= 0 && original[next] == jump.label)
				continue;
			code.remove(insn);
			result.add(insn);
			if (index + 1 < size && next != index + 1 && !AsmInsnUtil.isTerminalOrAlwaysTakeFlowControl(insn.getOpcode()))
				result.add(new JumpInsnNode(GOTO, labels[index + 1]));
		}
		if (labels[size] != null) result.add(labels[size]);
		code.clear();
		code.add(result);
		method.tryCatchBlocks = handlers;
		var keep = AsmInsnUtil.getControlFlowBoundaries(method);
		for (var local : method.localVariables) {
			keep.add(local.start);
			keep.add(local.end);
		}
		for (var insn : code.toArray())
			if (insn instanceof LabelNode label && !keep.contains(label)) code.remove(insn);
	}

	// Use an explicit stack even for long straight-line methods. A complemented index marks a return.
	private static int[] reversePostorder(Int2ObjectMap<List<Integer>> edges, AbstractInsnNode[] original) {
		int size = original.length;
		var work = new ArrayDeque<Integer>();
		var seen = new BitSet();
		int[] order = new int[size];
		int cursor = size;
		work.push(0);
		// Debug scopes and protected regions often end just after the last return.
		for (int i = size - 1; i > 0 && original[i] instanceof LabelNode; i--) work.push(i);
		while (!work.isEmpty()) {
			int i = work.pop();
			if (i < 0) {
				order[--cursor] = ~i;
			} else if (!seen.get(i)) {
				seen.set(i);
				work.push(~i);
				// Visit the default last so a shared case continuation follows all switch arms.
				int opcode = original[i].getOpcode();
				var successors = edges.get(i);
				for (int target : opcode == TABLESWITCH || opcode == LOOKUPSWITCH ? successors : successors.reversed())
					work.push(target);
			}
		}
		return cursor == 0 ? order : null;
	}

	// Consecutive entries for one handler have the same priority. Map their covered instructions
	// together so a split try block becomes a single range again when its pieces become adjacent.
	private static List<TryCatchBlockNode> remapHandlers(MethodNode method, AbstractInsnNode[] original,
	                                                    int[] order, LabelNode[] labels) {
		List<TryCatchBlockNode> result = new ArrayList<>();
		var table = method.tryCatchBlocks;
		for (int row = 0; row < table.size(); ) {
			var first = table.get(row);
			var covered = new BitSet();
			do {
				var block = table.get(row++);
				covered.set(method.instructions.indexOf(block.start), method.instructions.indexOf(block.end));
			} while (row < table.size() && table.get(row).handler == first.handler && Objects.equals(table.get(row).type, first.type));
			int start = -1, end = -1;
			for (int i = 0; i < order.length; i++) {
				int index = order[i];
				var insn = original[index];
				if (insn.getOpcode() < 0) continue;
				if (covered.get(index)) {
					if (start < 0) start = index;
					end = i + 1 < order.length ? order[i + 1] : order.length;
				} else if (start >= 0 && !canBridge(insn)) {
					result.add(new TryCatchBlockNode(label(labels, start), label(labels, end), first.handler, first.type));
					start = -1;
				}
			}
			if (start >= 0)
				result.add(new TryCatchBlockNode(label(labels, start), label(labels, end), first.handler, first.type));
		}
		return result;
	}

	// Between protected fragments, only bridge non-throwing transfers and primitive
	// constants. Even one call, field read, array access or division must keep the gap.
	private static boolean canBridge(AbstractInsnNode insn) {
		return insn instanceof VarInsnNode || insn instanceof JumpInsnNode ||
				insn.getOpcode() == ACONST_NULL || insn.getOpcode() == POP ||
				AsmInsnUtil.getNumericLiteral(insn) != null;
	}

	private static LabelNode label(LabelNode[] labels, int index) {
		if (labels[index] == null) labels[index] = new LabelNode();
		return labels[index];
	}
}
