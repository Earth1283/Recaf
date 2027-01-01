package software.coley.recaf.services.decompile.filter;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;
import software.coley.coldspot.analysis.DeadLocalEliminationPass;
import software.coley.coldspot.analysis.DiscardedExpressionPass;
import software.coley.recaf.services.deobfuscation.transform.generic.DeadCodeRemovingTransformer;
import software.coley.recaf.services.deobfuscation.transform.generic.EmptyControlFlowRemovingTransformer;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.analysis.ReInterpreter;
import software.coley.recaf.util.analysis.value.IntValue;
import software.coley.recaf.util.analysis.value.LongValue;
import software.coley.recaf.util.bytecode.LocalVariableCopies;

import java.util.HashSet;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Reconnects expressions split into temporary locals by stack-to-local obfuscation. */
final class LocalSpillRepair {
	private static final int MAX_GAP = 64;
	private static final long MAX_METHOD_SLOTS = 1_000_000;
	private final DeadCodeRemovingTransformer deadCode = new DeadCodeRemovingTransformer();
	private final DeadLocalEliminationPass locals = new DeadLocalEliminationPass();

	boolean repair(ClassNode owner) throws TransformationException, AnalyzerException {
		boolean changed = false;
		long remaining = 12_000_000;
		for (MethodNode method : owner.methods) {
			if (Thread.currentThread().isInterrupted()) break;
			var code = method.instructions;
			long slots = code.size() * (1L + method.maxLocals + method.maxStack);
			if (code.size() == 0 || code.size() > 32_000 || slots > MAX_METHOD_SLOTS || slots > remaining ||
					AsmInsnUtil.hasLegacySubroutine(method)) continue;
			var copies = LocalVariableCopies.selfCopies(code);
			boolean folded = foldXorTests(code);
			if (!folded && copies.isEmpty()) continue;
			remaining -= slots;
			copies.forEach(code::remove);
			changed = true;
			// Old frames describe the spilled locals. The caller regenerates them.
			for (var insn : code.toArray())
				if (insn instanceof FrameNode) code.remove(insn);
			deadCode.prune(owner, method);
			// A lone self-assignment is also common in ordinary code. Require stronger
			// evidence before simplifying the rest of the method.
			if (!folded && copies.size() < 4) continue;
			// Pruning an empty protected range also removes the handler's entry edge.
			if (folded) deadCode.prune(owner, method);
			if (collapseDuplicatePaths(code)) deadCode.prune(owner, method);
			SpillBlockLayout.restore(method);
			inlineNumbers(owner, method);
			for (int round = 0; round < 5; round++) {
				Set<VarInsnNode> lastReads = new HashSet<>();
				int removed = locals.eliminate(method, lastReads);
				boolean inlined = inlineSpills(code, lastReads);
				boolean discarded = DiscardedExpressionPass.remove(method) > 0;
				boolean threaded = EmptyControlFlowRemovingTransformer.simplify(method);
				if (threaded) deadCode.prune(owner, method);
				if (removed == 0 && !inlined && !discarded && !threaded) break;
			}
			// A spill or a jump may have been the last instruction in a protected range.
			deadCode.prune(owner, method);
			new Analyzer<>(new BasicVerifier()).analyzeAndComputeMaxs(owner.name, method);
		}
		return changed;
	}

	// A condition may pick between two copies of the same local transfers and tests.
	// Keep the evaluation (including effects and exceptions), discarding only the decision.
	private static boolean collapseDuplicatePaths(InsnList code) {
		boolean changed = false;
		for (var insn : code.toArray()) {
			if (!(insn instanceof JumpInsnNode jump) || jump.getOpcode() == GOTO) continue;
			AbstractInsnNode taken = jump.label;
			var other = jump.getNext();
			for (int i = 0; i < MAX_GAP && taken != null && other != null; i++) {
				if (taken == other) {
					code.set(jump, new InsnNode(AsmInsnUtil.getSizeConsumed(jump) == 2 ? POP2 : POP));
					changed = true;
					break;
				}
				if (taken.getOpcode() < 0 || taken.getOpcode() == GOTO) {
					taken = taken instanceof JumpInsnNode go ? go.label : taken.getNext();
				} else if (other.getOpcode() < 0 || other.getOpcode() == GOTO) {
					other = other instanceof JumpInsnNode go ? go.label : other.getNext();
				} else {
					if (taken.getOpcode() != other.getOpcode()) break;
					if (taken instanceof VarInsnNode a && other instanceof VarInsnNode b && a.var == b.var ||
							taken instanceof JumpInsnNode x && other instanceof JumpInsnNode y && x.label == y.label) {
						taken = taken.getNext();
						other = other.getNext();
					} else break;
				}
			}
		}
		return changed;
	}

	// Sharing one slot between a boolean return and an array index can make
	// decompilers use a boolean for both. Give each use its own literal instead.
	private static void inlineNumbers(ClassNode owner, MethodNode method) {
		var code = method.instructions;
		try {
			var frames = new Analyzer<>(new ReInterpreter(null)).analyze(owner.name, method);
			var instructions = code.toArray();
			for (int i = 0; i < instructions.length; i++) {
				if (!(instructions[i] instanceof VarInsnNode load) || frames[i] == null) continue;
				var value = frames[i].getLocal(load.var);
				if (load.getOpcode() == ILOAD && value instanceof IntValue n && n.value().isPresent())
					code.set(load, AsmInsnUtil.intToInsn(n.value().getAsInt()));
				else if (load.getOpcode() == LLOAD && value instanceof LongValue n && n.value().isPresent())
					code.set(load, AsmInsnUtil.longToInsn(n.value().getAsLong()));
			}
		} catch (AnalyzerException ignored) {
			// The local rewrites do not depend on constant propagation.
		}
	}

	// t = x ^ y; u = t ^ y; v = u ^ x; if (v ...). Only the final expression and
	// branch are constant. Leave the stores for liveness to handle if any result escapes.
	private static boolean foldXorTests(InsnList code) {
		boolean changed = false;
		var a = code.toArray();
		for (int i = 0; i + 13 < a.length; i++) {
			if (a[i + 2].getOpcode() != IXOR || a[i + 6].getOpcode() != IXOR || a[i + 10].getOpcode() != IXOR ||
					!(a[i + 13] instanceof JumpInsnNode jump) || (jump.getOpcode() != IFEQ && jump.getOpcode() != IFNE))
				continue;
			int x = slot(a[i], ILOAD), y = slot(a[i + 1], ILOAD);
			int t = slot(a[i + 3], ISTORE), u = slot(a[i + 7], ISTORE), v = slot(a[i + 11], ISTORE);
			if (x < 0 || y < 0 || t < 0 || u < 0 || v < 0 || t == x || t == y || u == x ||
					slot(a[i + 4], ILOAD) != t || slot(a[i + 5], ILOAD) != y ||
					slot(a[i + 8], ILOAD) != u || slot(a[i + 9], ILOAD) != x || slot(a[i + 12], ILOAD) != v)
				continue;
			code.set(a[i + 8], new InsnNode(ICONST_0));
			code.remove(a[i + 9]);
			code.remove(a[i + 10]);
			code.remove(a[i + 12]);
			if (jump.getOpcode() == IFEQ) code.set(jump, new JumpInsnNode(GOTO, jump.label));
			else code.remove(jump);
			i += 13;
			changed = true;
		}
		return changed;
	}

	private static int slot(AbstractInsnNode insn, int opcode) {
		return insn instanceof VarInsnNode var && var.getOpcode() == opcode ? var.var : -1;
	}

	// Leave a single-use value on the stack. Intervening instructions must operate
	// entirely above it and restore the original stack height before the reload.
	private static boolean inlineSpills(InsnList code, Set<VarInsnNode> lastReads) {
		boolean changed = false;
		for (var insn = code.getFirst(); insn != null; ) {
			var next = insn.getNext();
			if (insn instanceof VarInsnNode store && AsmInsnUtil.isVarStore(store.getOpcode())) {
				var load = reload(store);
				if (load != null && lastReads.contains(load)) {
					next = next == load ? load.getNext() : next;
					code.remove(store);
					code.remove(load);
					changed = true;
				} else if (next instanceof VarInsnNode receiver && receiver.getOpcode() == ALOAD &&
						receiver.getNext() instanceof VarInsnNode argument && argument.var == store.var &&
						argument.getOpcode() - ILOAD == store.getOpcode() - ISTORE && lastReads.contains(argument) &&
						(receiver.var < store.var || receiver.var >= store.var + AsmInsnUtil.getSizeConsumed(store))) {
					// x = expression; receiver.method(x). Only the receiver load moves,
					// and only if the expression cannot change that local.
					var start = expressionStart(store);
					if (start != null) {
						next = argument.getNext();
						code.remove(store);
						code.remove(receiver);
						code.remove(argument);
						code.insertBefore(start, receiver);
						changed = true;
					}
				}
			}
			insn = next;
		}
		return changed;
	}

	private static AbstractInsnNode expressionStart(VarInsnNode store) {
		int needed = AsmInsnUtil.getSizeConsumed(store);
		var insn = store.getPrevious();
		for (int i = 0; i < 512 && insn != null; i++, insn = insn.getPrevious()) {
			int op = insn.getOpcode();
			if (barrier(insn) || AsmInsnUtil.isVarStore(op)) return null;
			if (op == DUP && needed < 2) return null;
			needed -= AsmInsnUtil.getSizeProduced(insn);
			if (needed < 0) return null;
			needed += AsmInsnUtil.getSizeConsumed(insn);
			if (needed == 0) return insn;
		}
		return null;
	}

	private static boolean barrier(AbstractInsnNode insn) {
		int op = insn.getOpcode();
		return op < 0 || AsmInsnUtil.isFlowControl(insn) || AsmInsnUtil.isTerminalOrAlwaysTakeFlowControl(op) ||
				(op > DUP && op <= SWAP) || insn instanceof IincInsnNode ||
				(insn instanceof LdcInsnNode ldc && ldc.cst instanceof ConstantDynamic);
	}

	private static VarInsnNode reload(VarInsnNode store) {
		int width = AsmInsnUtil.getSizeConsumed(store);
		int depth = 0;
		var insn = store.getNext();
		for (int i = 0; i < MAX_GAP && insn != null; i++, insn = insn.getNext()) {
			int op = insn.getOpcode();
			if (barrier(insn) || (op == DUP || op == CHECKCAST) && depth == 0)
				return null;
			if (insn instanceof VarInsnNode var) {
				if (var.var == store.var)
					return depth == 0 && op - ILOAD == store.getOpcode() - ISTORE ? var : null;
				int otherWidth = AsmInsnUtil.getSizeConsumed(var) + AsmInsnUtil.getSizeProduced(var);
				if (var.var < store.var + width && store.var < var.var + otherWidth) return null;
			}
			depth -= AsmInsnUtil.getSizeConsumed(insn);
			if (depth < 0) return null;
			depth += AsmInsnUtil.getSizeProduced(insn);
		}
		return null;
	}
}
