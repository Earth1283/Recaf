package software.coley.recaf.util.bytecode;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.recaf.util.AsmInsnUtil;

import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Recognizes locals pushed together and popped back into their original slots. */
public final class LocalVariableCopies {
	private LocalVariableCopies() {}

	/**
	 * @return Both instructions of each redundant load/store pair. Other pairs in the same
	 * run can move values between different slots. Never cross an instruction or label.
	 */
	@Nonnull
	public static Set<VarInsnNode> selfCopies(@Nonnull InsnList code) {
		Set<VarInsnNode> copies = new HashSet<>();
		BitSet written = new BitSet();
		for (var insn : code) {
			if (!(insn instanceof VarInsnNode) || !AsmInsnUtil.isVarStore(insn.getOpcode())) continue;
			written.clear();
			var left = insn.getPrevious();
			var right = insn;
			while (left instanceof VarInsnNode load && AsmInsnUtil.isVarLoad(load.getOpcode()) &&
					right instanceof VarInsnNode store && store.getOpcode() - ISTORE == load.getOpcode() - ILOAD) {
				int slot = store.var;
				int width = AsmInsnUtil.getSizeConsumed(store);
				// An inner store can overwrite what the outer pair restores, even just half a long.
				if (slot == load.var && !written.get(slot) && (width == 1 || !written.get(slot + 1))) {
					copies.add(load);
					copies.add(store);
				} else {
					written.set(slot, slot + width);
				}
				left = left.getPrevious();
				right = right.getNext();
			}
		}
		return copies;
	}
}
