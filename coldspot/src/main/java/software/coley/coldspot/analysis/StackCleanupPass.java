package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static org.objectweb.asm.Opcodes.*;

/** Intra-block cleanup of discarded expressions and redundant stack traffic. */
public final class StackCleanupPass {
	/** @return Net number of removed instructions, preserving nonempty ranges between adjacent labels. */
	public int cleanup(@Nonnull MethodNode method) {
		InsnList code = method.instructions;
		int before = code.size();
		DiscardedExpressionPass.remove(method);
		for (AbstractInsnNode insn = code.getFirst(); insn != null; ) {
			AbstractInsnNode next = insn.getNext();
			int op = insn.getOpcode();
			if (op < 0 || next == null) {
				insn = next;
				continue;
			}
			int after = next.getOpcode();
			if ((op == GOTO && isFallthroughGoto((JumpInsnNode) insn)) ||
					(op == NOP && (after >= 0 || insn.getPrevious() == null || insn.getPrevious().getOpcode() >= 0))) {
				insn = remove(code, insn, next);
			} else if ((after == POP && (op == DUP || isPureCat1Push(insn))) ||
					(after == POP2 && (op == DUP2 || isPureCat2Push(insn)))) {
				insn = remove(code, insn, next.getNext());
			} else if (after == POP && isPureUnaryCat1(op)) {
				insn = remove(code, insn, next);
			} else if (after == POP && isPureBinaryCat1(op)) {
				AbstractInsnNode prev = insn.getPrevious();
				code.set(insn, new InsnNode(POP));
				insn = prev != null ? prev : next;
			} else if (after == NEWARRAY && intLiteral(insn) != null) {
				AbstractInsnNode pop = deadArrayEnd(insn, (IntInsnNode) next);
				insn = pop == null ? next : remove(code, insn, pop.getNext());
			} else insn = next;
		}
		DiscardedExpressionPass.remove(method);
		return before - code.size();
	}

	// Back up one instruction to consider newly adjacent producers. Never cross a label.
	private static AbstractInsnNode remove(InsnList code, AbstractInsnNode start, AbstractInsnNode end) {
		AbstractInsnNode previous = start.getPrevious();
		if (previous != null && previous.getOpcode() < 0 && end != null && end.getOpcode() < 0)
			code.insertBefore(start, new InsnNode(NOP));
		while (start != end) {
			AbstractInsnNode next = start.getNext();
			code.remove(start);
			start = next;
		}
		return previous == null ? end : previous;
	}

	// Require a known nonnegative size, matching primitive stores and in-bounds indices. An arbitrary
	// ILOAD count can throw, and ANEWARRAY/AASTORE can resolve a class or fail an array store check.
	private static AbstractInsnNode deadArrayEnd(AbstractInsnNode count, IntInsnNode allocation) {
		int length = intLiteral(count);
		if (length < 0 || length > 1_000_000) return null;
		int store = switch (allocation.operand) {
			case T_BYTE, T_BOOLEAN -> BASTORE;
			case T_CHAR -> CASTORE;
			case T_SHORT -> SASTORE;
			case T_INT -> IASTORE;
			case T_LONG -> LASTORE;
			case T_FLOAT -> FASTORE;
			case T_DOUBLE -> DASTORE;
			default -> -1;
		};
		AbstractInsnNode cursor = allocation.getNext();
		while (cursor != null && cursor.getOpcode() == DUP) {
			AbstractInsnNode index = cursor.getNext();
			if (index == null || index.getNext() == null) return null;
			Integer i = intLiteral(index);
			AbstractInsnNode value = index.getNext();
			if (i == null || i < 0 || i >= length || value.getNext() == null || value.getNext().getOpcode() != store)
				return null;
			if (store == LASTORE || store == DASTORE ? !isPureCat2Push(value) : !isPureCat1Push(value)) return null;
			cursor = value.getNext().getNext();
		}
		return cursor != null && cursor.getOpcode() == POP ? cursor : null;
	}

	private static boolean isFallthroughGoto(JumpInsnNode jump) {
		for (AbstractInsnNode cur = jump.getNext(); cur != null && cur.getOpcode() < 0; cur = cur.getNext())
			if (cur == jump.label) return true;
		return false;
	}

	private static Integer intLiteral(AbstractInsnNode insn) {
		int op = insn.getOpcode();
		if (op >= ICONST_M1 && op <= ICONST_5) return op - ICONST_0;
		if (op == BIPUSH || op == SIPUSH) return ((IntInsnNode) insn).operand;
		if (insn instanceof LdcInsnNode literal && literal.cst instanceof Integer n) return n;
		return null;
	}

	private static boolean isPureCat1Push(AbstractInsnNode insn) {
		if (insn instanceof LdcInsnNode load)
			return load.cst instanceof Integer || load.cst instanceof Float || load.cst instanceof String;
		return switch (insn.getOpcode()) {
			case ACONST_NULL, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5,
					FCONST_0, FCONST_1, FCONST_2, BIPUSH, SIPUSH, ILOAD, FLOAD, ALOAD -> true;
			default -> false;
		};
	}

	private static boolean isPureCat2Push(AbstractInsnNode insn) {
		if (insn instanceof LdcInsnNode load) return load.cst instanceof Long || load.cst instanceof Double;
		return switch (insn.getOpcode()) {
			case LCONST_0, LCONST_1, DCONST_0, DCONST_1, LLOAD, DLOAD -> true;
			default -> false;
		};
	}

	private static boolean isPureUnaryCat1(int op) {
		return switch (op) {
			case INEG, FNEG, I2B, I2C, I2S, I2F, F2I -> true;
			default -> false;
		};
	}

	private static boolean isPureBinaryCat1(int op) {
		return switch (op) {
			case IADD, ISUB, IMUL, ISHL, ISHR, IUSHR, IAND, IOR, IXOR,
					FADD, FSUB, FMUL, FDIV, FREM, FCMPL, FCMPG -> true;
			default -> false;
		};
	}
}
