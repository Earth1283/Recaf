package software.coley.coldspot.analysis;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.coldspot.vm.LocalFlowAnalysis;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Rewrites method calls whose return value was proven constant during ColdSpot analysis
 * into direct constant pushes ({@code ICONST}/{@code BIPUSH}/{@code SIPUSH}/{@code LDC}).
 */
public final class ConstantFoldingPass {
	/**
	 * Folds proven-pure constant calls and standard string concatenations in {@code method}.
	 *
	 * @param owner
	 * 		Owning class.
	 * @param method
	 * 		Target method to rewrite in place.
	 * @param result
	 * 		Execution result for {@code method}.
	 *
	 * @return Number of call sites folded.
	 */
	public int fold(@Nonnull ClassNode owner, @Nonnull MethodNode method, @Nonnull ExecutionResult result) {
		return fold(owner, method, result, ignored -> {});
	}

	/** Reports each replaced call so a later pass can check whether its target is still used. */
	public int fold(@Nonnull ClassNode owner, @Nonnull MethodNode method, @Nonnull ExecutionResult result,
	                @Nonnull Consumer<MethodInsnNode> onFold) {
		if (result.truncatedByBudget()) {
			return 0;
		}
		InsnList insns = method.instructions;
		List<FoldReplacement> replacements = new ArrayList<>();
		boolean identitySensitive = observesIdentity(method);
		for (int i = 0; i < insns.size(); i++) {
			AbstractInsnNode insn = insns.get(i);
			String descriptor;
			if (insn instanceof MethodInsnNode call) {
				if ("<init>".equals(call.name)) continue;
				descriptor = call.desc;
			} else if (insn instanceof InvokeDynamicInsnNode indy &&
					indy.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory")) {
				descriptor = indy.desc;
			} else continue;
			InstructionSite site = new InstructionSite(owner.name, method.name, method.desc, i);
			if (!result.isPureCall(site)) continue;
			String string = result.constantStringAt(site);
			AbstractInsnNode literal = string != null && !identitySensitive
					? javaConstantToInsn(string) : toConstantInsn(result.producedValues().get(site));
			if (literal != null) replacements.add(new FoldReplacement(insn, descriptor, literal));
		}

		return replace(insns, replacements, onFold);
	}

	/** Calls with independent numeric proofs, even if the enclosing execution was truncated. */
	public int fold(@Nonnull MethodNode method, @Nonnull LocalFlowAnalysis flow, @Nonnull Consumer<MethodInsnNode> onFold) {
		List<FoldReplacement> replacements = new ArrayList<>();
		for (AbstractInsnNode node : method.instructions) {
			if (node instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKESTATIC) {
				AbstractInsnNode literal = toConstantInsn(flow.constants().get(node));
				if (literal != null) replacements.add(new FoldReplacement(call, call.desc, literal));
			}
		}
		return replace(method.instructions, replacements, onFold);
	}

	private static int replace(InsnList insns, List<FoldReplacement> replacements, Consumer<MethodInsnNode> onFold) {
		for (FoldReplacement rep : replacements) {
			AbstractInsnNode target = rep.target;
			Type[] argTypes = Type.getArgumentTypes(rep.descriptor);
			for (int i = argTypes.length - 1; i >= 0; i--)
				insns.insertBefore(target, new InsnNode(argTypes[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP));
			if (target instanceof MethodInsnNode call) {
				if (call.getOpcode() != Opcodes.INVOKESTATIC) insns.insertBefore(call, new InsnNode(Opcodes.POP));
				onFold.accept(call);
			}
			insns.set(target, rep.constantInsn);
		}
		return replacements.size();
	}

	/**
	 * Folds {@code GETSTATIC} reads of effectively-final static fields whose values were proven constant.
	 */
	public int foldStaticFields(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nonnull Map<FieldKey, Object> constantStaticFields
	) {
		if (constantStaticFields.isEmpty()) {
			return 0;
		}
		InsnList insns = method.instructions;
		boolean identitySensitive = observesIdentity(method);
		List<FieldReplacement> replacements = new ArrayList<>();
		for (int i = 0; i < insns.size(); i++) {
			AbstractInsnNode insn = insns.get(i);
			if (insn.getOpcode() != Opcodes.GETSTATIC || !(insn instanceof FieldInsnNode fi)) {
				continue;
			}
			if ("<clinit>".equals(method.name) && owner.name.equals(fi.owner)) {
				continue;
			}
			Object cst = constantStaticFields.get(new FieldKey(fi.owner, fi.name, fi.desc));
			if (cst == null || (cst instanceof String && identitySensitive)) {
				continue;
			}
			AbstractInsnNode constInsn = javaConstantToInsn(cst);
			if (constInsn != null) {
				replacements.add(new FieldReplacement(fi, constInsn));
			}
		}
		for (FieldReplacement rep : replacements) {
			insns.insertBefore(rep.target, rep.constantInsn);
			insns.remove(rep.target);
		}
		return replacements.size();
	}

	/** Fold a complete contiguous computation, stopping at effects, possible traps and block boundaries. */
	public int foldComputations(@Nonnull MethodNode method, @Nonnull LocalFlowAnalysis flow) {
		InsnList code = method.instructions;
		int count = 0;
		for (AbstractInsnNode end = code.getLast(); end != null; ) {
			ColdValue result = end instanceof MethodInsnNode ? null : flow.constants().get(end);
			AbstractInsnNode literal = toConstantInsn(result);
			AbstractInsnNode start = literal == null ? null : DiscardedExpressionPass.findStart(end, result.getSize());
			if (start == null) {
				end = end.getPrevious();
				continue;
			}
			AbstractInsnNode previous = start.getPrevious();
			while (start != end) {
				AbstractInsnNode next = start.getNext();
				code.remove(start);
				start = next;
			}
			code.set(end, literal);
			count++;
			end = previous;
		}
		return count;
	}

	private static boolean observesIdentity(MethodNode method) {
		for (AbstractInsnNode insn : method.instructions) {
			int op = insn.getOpcode();
			if (op == Opcodes.IF_ACMPEQ || op == Opcodes.IF_ACMPNE || op == Opcodes.MONITORENTER ||
					op == Opcodes.MONITOREXIT || (insn instanceof MethodInsnNode call && call.name.equals("identityHashCode")))
				return true;
		}
		return false;
	}

	@Nullable
	private static AbstractInsnNode javaConstantToInsn(@Nonnull Object cst) {
		if (cst instanceof Integer i) {
			return intConstantInsn(i);
		}
		if (cst instanceof Long l) {
			long v = l;
			if (v == 0L) return new InsnNode(Opcodes.LCONST_0);
			if (v == 1L) return new InsnNode(Opcodes.LCONST_1);
			return new LdcInsnNode(v);
		}
		if (cst instanceof Float f) {
			float v = f;
			if (Float.floatToRawIntBits(v) == Float.floatToRawIntBits(0.0f)) return new InsnNode(Opcodes.FCONST_0);
			if (v == 1.0f) return new InsnNode(Opcodes.FCONST_1);
			if (v == 2.0f) return new InsnNode(Opcodes.FCONST_2);
			return new LdcInsnNode(v);
		}
		if (cst instanceof Double d) {
			double v = d;
			if (Double.doubleToRawLongBits(v) == Double.doubleToRawLongBits(0.0d)) return new InsnNode(Opcodes.DCONST_0);
			if (v == 1.0d) return new InsnNode(Opcodes.DCONST_1);
			return new LdcInsnNode(v);
		}
		if (cst instanceof String s) {
			int bytes = 0;
			for (int i = 0; i < s.length(); i++) {
				char c = s.charAt(i);
				bytes += c >= 1 && c <= 127 ? 1 : c <= 2047 ? 2 : 3;
				if (bytes > 65535) return null;
			}
			return new LdcInsnNode(s);
		}
		return null;
	}

	@Nullable
	private static AbstractInsnNode toConstantInsn(@Nullable ColdValue value) {
		return switch (value) {
			case ColdValue.ConcreteInt i -> intConstantInsn(i.value());
			case ColdValue.ConcreteLong l -> javaConstantToInsn(l.value());
			case ColdValue.ConcreteFloat f -> javaConstantToInsn(f.value());
			case ColdValue.ConcreteDouble d -> javaConstantToInsn(d.value());
			case ColdValue.NullRef ignored -> new InsnNode(Opcodes.ACONST_NULL);
			case null, default -> null;
		};
	}

	@Nonnull
	private static AbstractInsnNode intConstantInsn(int value) {
		if (value >= -1 && value <= 5) {
			return new InsnNode(Opcodes.ICONST_0 + value);
		}
		if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
			return new IntInsnNode(Opcodes.BIPUSH, value);
		}
		if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
			return new IntInsnNode(Opcodes.SIPUSH, value);
		}
		return new LdcInsnNode(value);
	}

	private record FoldReplacement(@Nonnull AbstractInsnNode target, @Nonnull String descriptor, @Nonnull AbstractInsnNode constantInsn) {
	}

	private record FieldReplacement(@Nonnull FieldInsnNode target, @Nonnull AbstractInsnNode constantInsn) {
	}
}
