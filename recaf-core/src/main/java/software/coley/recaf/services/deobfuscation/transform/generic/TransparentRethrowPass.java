package software.coley.recaf.services.deobfuscation.transform.generic;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Identifies handlers which merely propagate the original exception. */
final class TransparentRethrowPass {
	private final String owner;
	private final Set<String> identities = new HashSet<>();

	TransparentRethrowPass(ClassNode node) {
		owner = node.name;
		for (MethodNode method : node.methods) {
			if ((method.access & (ACC_STATIC | ACC_SYNCHRONIZED)) != ACC_STATIC ||
					!method.tryCatchBlocks.isEmpty() || !method.desc.startsWith("(L"))
				continue;
			int end = method.desc.indexOf(';');
			if (end < 0 || !method.desc.substring(end + 1).equals(")" + method.desc.substring(1, end + 1)))
				continue;
			var load = executable(method.instructions.getFirst());
			if (load instanceof VarInsnNode v && v.getOpcode() == ALOAD && v.var == 0) {
				var ret = executable(load.getNext());
				if (ret != null && ret.getOpcode() == ARETURN)
					identities.add(method.name + method.desc);
			}
		}
	}

	boolean remove(MethodNode method) {
		var blocks = method.tryCatchBlocks;
		if (blocks.isEmpty() || blocks.size() > 1024) return false;
		var code = method.instructions;
		BitSet protectedCode = new BitSet();
		for (var block : blocks)
			protectedCode.set(code.indexOf(block.start), code.indexOf(block.end));

		// JVM handlers are ordered. Removing an earlier match must never expose a later real catch.
		BitSet later = new BitSet();
		boolean changed = false;
		var iterator = blocks.listIterator(blocks.size());
		while (iterator.hasPrevious()) {
			var block = iterator.previous();
			int start = code.indexOf(block.start);
			int end = code.indexOf(block.end);
			int overlap = later.nextSetBit(start);
			var first = executable(block.handler);
			var last = first;
			if (first instanceof MethodInsnNode call && call.getOpcode() == INVOKESTATIC &&
					owner.equals(call.owner) && identities.contains(call.name + call.desc))
				last = executable(call.getNext());
			if ((overlap < 0 || overlap >= end) && last != null && last.getOpcode() == ATHROW &&
					!protectedCode.get(code.indexOf(first)) && !protectedCode.get(code.indexOf(last))) {
				iterator.remove();
				changed = true;
			} else {
				later.set(start, end);
			}
		}
		return changed;
	}

	private static AbstractInsnNode executable(AbstractInsnNode insn) {
		while (insn != null && insn.getOpcode() < 0)
			insn = insn.getNext();
		return insn;
	}
}
