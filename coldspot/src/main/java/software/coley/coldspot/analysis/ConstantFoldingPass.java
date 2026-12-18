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
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.vm.ExecutionResult;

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
	 * Folds proven-constant {@code INVOKESTATIC} and {@code INVOKEVIRTUAL} sites in {@code method}.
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
		for (int i = 0; i < insns.size(); i++) {
			AbstractInsnNode insn = insns.get(i);
			int opcode = insn.getOpcode();
			if (opcode != Opcodes.INVOKESTATIC && opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKESPECIAL) {
				continue;
			}
			MethodInsnNode mi = (MethodInsnNode) insn;
			if (opcode == Opcodes.INVOKESPECIAL && "<init>".equals(mi.name)) {
				continue;
			}
			InstructionSite site = new InstructionSite(owner.name, method.name, method.desc, i);
			if (!result.isPureCall(site)) {
				continue;
			}
			String constStr = result.constantStringAt(site);
			AbstractInsnNode constInsn = null;
			if (constStr != null) {
				constInsn = new LdcInsnNode(constStr);
			} else {
				ColdValue produced = result.producedValues().get(site);
				if (produced != null) {
					constInsn = toConstantInsn(produced);
				}
			}
			if (constInsn != null) {
				replacements.add(new FoldReplacement(mi, constInsn));
			}
		}

		for (FoldReplacement rep : replacements) {
			MethodInsnNode mi = rep.target;
			Type[] argTypes = Type.getArgumentTypes(mi.desc);
			for (int i = argTypes.length - 1; i >= 0; i--) {
				int popOpcode = argTypes[i].getSize() == 2 ? Opcodes.POP2 : Opcodes.POP;
				insns.insertBefore(mi, new InsnNode(popOpcode));
			}
			if (mi.getOpcode() == Opcodes.INVOKEVIRTUAL || mi.getOpcode() == Opcodes.INVOKESPECIAL) {
				insns.insertBefore(mi, new InsnNode(Opcodes.POP));
			}
			insns.insertBefore(mi, rep.constantInsn);
			insns.remove(mi);
			onFold.accept(mi);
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
			if (cst == null) {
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
			return new LdcInsnNode(s);
		}
		return null;
	}

	@Nullable
	private static AbstractInsnNode toConstantInsn(@Nonnull ColdValue value) {
		if (value instanceof ColdValue.ConcreteInt ci) {
			return intConstantInsn(ci.value());
		}
		if (value instanceof ColdValue.ConcreteLong cl) {
			long v = cl.value();
			if (v == 0L) return new InsnNode(Opcodes.LCONST_0);
			if (v == 1L) return new InsnNode(Opcodes.LCONST_1);
			return new LdcInsnNode(v);
		}
		if (value instanceof ColdValue.ConcreteFloat cf) {
			float v = cf.value();
			if (Float.floatToRawIntBits(v) == Float.floatToRawIntBits(0.0f)) return new InsnNode(Opcodes.FCONST_0);
			if (v == 1.0f) return new InsnNode(Opcodes.FCONST_1);
			if (v == 2.0f) return new InsnNode(Opcodes.FCONST_2);
			return new LdcInsnNode(v);
		}
		if (value instanceof ColdValue.ConcreteDouble cd) {
			double v = cd.value();
			if (Double.doubleToRawLongBits(v) == Double.doubleToRawLongBits(0.0d)) return new InsnNode(Opcodes.DCONST_0);
			if (v == 1.0d) return new InsnNode(Opcodes.DCONST_1);
			return new LdcInsnNode(v);
		}
		return null;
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

	private record FoldReplacement(@Nonnull MethodInsnNode target, @Nonnull AbstractInsnNode constantInsn) {
	}

	private record FieldReplacement(@Nonnull FieldInsnNode target, @Nonnull AbstractInsnNode constantInsn) {
	}
}
