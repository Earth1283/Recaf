package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import static org.objectweb.asm.Opcodes.*;

/** Removes complete, non-throwing arithmetic trees consumed only by POP or POP2. */
public final class DiscardedExpressionPass {
	private DiscardedExpressionPass() {}

	/** @return Number of instructions removed, net of any range-preserving NOPs. */
	public static int remove(@Nonnull MethodNode method) {
		var code = method.instructions;
		int before = code.size();
		for (var end = code.getFirst(); end != null; ) {
			var next = end.getNext();
			int op = end.getOpcode();
			if (op == POP || op == POP2) {
				var start = findStart(end.getPrevious(), op == POP ? 1 : 2);
				if (start != null) {
					// Keep a nonempty bytecode range between adjacent debug / handler labels.
					if (start.getPrevious() != null && start.getPrevious().getOpcode() < 0 &&
							next != null && next.getOpcode() < 0)
						code.insertBefore(start, new InsnNode(NOP));
					while (start != next) {
						var following = start.getNext();
						code.remove(start);
						start = following;
					}
				}
			}
			end = next;
		}
		return before - code.size();
	}

	// Walk backwards in stack slots. A label, stack shuffle, or unrecognized producer ends the proof.
	static AbstractInsnNode findStart(AbstractInsnNode insn, int needed) {
		for (; insn != null; insn = insn.getPrevious()) {
			int produced = 1;
			int consumed = 0;
			switch (insn.getOpcode()) {
				case ACONST_NULL, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5,
						BIPUSH, SIPUSH, FCONST_0, FCONST_1, FCONST_2, ILOAD, FLOAD, ALOAD -> {}
				case LCONST_0, LCONST_1, DCONST_0, DCONST_1, LLOAD, DLOAD -> produced = 2;
				case LDC -> {
					Object c = ((LdcInsnNode) insn).cst;
					if (c instanceof Long || c instanceof Double) produced = 2;
					else if (!(c instanceof Integer || c instanceof Float || c instanceof String)) return null;
				}
				case IADD, ISUB, IMUL, IXOR, IAND, IOR, ISHL, ISHR, IUSHR,
						FADD, FSUB, FMUL, FDIV, FREM, FCMPL, FCMPG -> consumed = 2;
				case LCMP, DCMPL, DCMPG -> consumed = 4;
				case LADD, LSUB, LMUL, LXOR, LAND, LOR, DADD, DSUB, DMUL, DDIV, DREM -> {
					produced = 2;
					consumed = 4;
				}
				case INEG, FNEG, I2B, I2C, I2S, I2F, F2I -> consumed = 1;
				case LNEG, DNEG, D2L, L2D -> produced = consumed = 2;
				case I2L, I2D, F2L, F2D -> {
					produced = 2;
					consumed = 1;
				}
				case L2I, L2F, D2I, D2F -> consumed = 2;
				case INVOKESTATIC -> {
					var call = (MethodInsnNode) insn;
					if (call.itf || !(call.name.equals("rotateRight") || call.name.equals("rotateLeft")))
						return null;
					if (call.owner.equals("java/lang/Integer") && call.desc.equals("(II)I"))
						consumed = 2;
					else if (call.owner.equals("java/lang/Long") && call.desc.equals("(JI)J")) {
						produced = 2;
						consumed = 3;
					} else return null;
				}
				case LSHL, LSHR, LUSHR -> {
					produced = 2;
					consumed = 3;
				}
				default -> { return null; }
			}
			if (needed < produced) return null;
			needed += consumed - produced;
			if (needed == 0) return insn;
		}
		return null;
	}
}
