package software.coley.recaf.services.deobfuscation.transform.generic;

import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.recaf.util.AsmInsnUtil;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.objectweb.asm.Opcodes.*;

/**
 * Restores the literals in javac's two-switch string dispatch. Leave the comparisons, collision
 * chains and all edges intact so the decompiler can reconstruct the source switch itself.
 */
final class StringSwitchPass {
	private static final String STRING_FACTORY = "()Ljava/lang/String;";
	private final ClassResolver resolver;
	private final ClassNode owner;
	private final Map<String, MethodNode> factories = new HashMap<>();
	private final Map<String, Optional<String>> strings = new HashMap<>();
	private final Map<String, ClassNode> decoders = new HashMap<>();
	private int remaining = 128;

	StringSwitchPass(ClassResolver resolver, ClassNode owner) {
		this.resolver = resolver;
		this.owner = owner;
		for (MethodNode method : owner.methods)
			if (STRING_FACTORY.equals(method.desc) && eligible(method))
				factories.put(method.name, method);
	}

	boolean simplify(MethodNode method) {
		boolean stringSwitch = false;
		boolean changed = false;
		for (var insn : method.instructions) {
			if (!(insn instanceof LookupSwitchInsnNode lookup) ||
					!isStringHashSwitch(lookup))
				continue;
			stringSwitch = true;
			for (int i = 0; i < lookup.labels.size(); i++) {
				var load = AsmInsnUtil.getNextInsn(lookup.labels.get(i));
				if (load == null || load.getOpcode() != ALOAD ||
						!(load.getNext() instanceof MethodInsnNode call) || call.getOpcode() != INVOKESTATIC ||
						!owner.name.equals(call.owner) || !STRING_FACTORY.equals(call.desc) ||
						!stringCall(call.getNext(), "equals", "(Ljava/lang/Object;)Z"))
					continue;
				if (Thread.currentThread().isInterrupted()) return changed;
				var label = strings.computeIfAbsent(call.name, this::decode);
				if (label.isPresent() && label.get().hashCode() == lookup.keys.get(i)) {
					method.instructions.set(call, new LdcInsnNode(label.get()));
					changed = true;
				}
			}
		}
		if (stringSwitch) changed |= foldRotations(method);
		return changed;
	}

	// CFR needs the synthetic string copy immediately before the case index initialization.
	static boolean isSelectorCopy(VarInsnNode store) {
		if (store.getOpcode() != ASTORE) return false;
		var initial = AsmInsnUtil.getNextInsn(store);
		if (initial == null || !AsmInsnUtil.isConstIntValue(initial) || AsmInsnUtil.getConstIntValue(initial) != -1)
			return false;
		var index = AsmInsnUtil.getNextInsn(initial);
		if (index == null || index.getOpcode() != ISTORE ||
				!(AsmInsnUtil.getNextInsn(index) instanceof VarInsnNode load) || load.getOpcode() != ALOAD ||
				load.var != store.var) return false;
		var hash = AsmInsnUtil.getNextInsn(load);
		return stringCall(hash, "hashCode", "()I") && AsmInsnUtil.getNextInsn(hash) instanceof LookupSwitchInsnNode;
	}

	static boolean isStringHashSwitch(LookupSwitchInsnNode lookup) {
		return stringCall(AsmInsnUtil.getPreviousInsn(lookup), "hashCode", "()I");
	}

	private static boolean stringCall(AbstractInsnNode insn, String name, String desc) {
		return insn instanceof MethodInsnNode call && call.getOpcode() == INVOKEVIRTUAL &&
				"java/lang/String".equals(call.owner) && name.equals(call.name) && desc.equals(call.desc);
	}

	// Match contiguous instructions only. A label inside the expression could be another entry point.
	private static boolean foldRotations(MethodNode method) {
		boolean changed = false;
		var code = method.instructions;
		for (var insn = code.getFirst(); insn != null; insn = insn.getNext()) {
			if (!(insn instanceof MethodInsnNode call) || !rotation(call)) continue;
			var distance = call.getPrevious();
			var value = distance == null ? null : distance.getPrevious();
			var mask = call.getNext();
			if (value == null || !AsmInsnUtil.isConstIntValue(value) || !AsmInsnUtil.isConstIntValue(distance) ||
					mask == null || !AsmInsnUtil.isConstIntValue(mask) || mask.getNext() == null ||
					mask.getNext().getOpcode() != IXOR)
				continue;
			int x = AsmInsnUtil.getConstIntValue(value);
			int n = AsmInsnUtil.getConstIntValue(distance);
			int rotated = call.name.equals("rotateLeft") ? Integer.rotateLeft(x, n) : Integer.rotateRight(x, n);
			var literal = AsmInsnUtil.intToInsn(rotated ^ AsmInsnUtil.getConstIntValue(mask));
			code.set(value, literal);
			code.remove(distance);
			code.remove(call);
			code.remove(mask.getNext());
			code.remove(mask);
			insn = literal;
			changed = true;
		}
		return changed;
	}

	private static boolean rotation(MethodInsnNode call) {
		return call.getOpcode() == INVOKESTATIC && !call.itf && "java/lang/Integer".equals(call.owner) &&
				"(II)I".equals(call.desc) && ("rotateLeft".equals(call.name) || "rotateRight".equals(call.name));
	}

	private static boolean eligible(MethodNode method) {
		return (method.access & (ACC_STATIC | ACC_SYNCHRONIZED)) == ACC_STATIC &&
				method.instructions.size() <= 1024 && method.maxLocals <= 32 && method.tryCatchBlocks.isEmpty();
	}

	private Optional<String> decode(String name) {
		var factory = factories.get(name);
		if (factory == null || remaining-- <= 0) return Optional.empty();
		try {
			// The decoder may mutate its argument. Only accept a fresh, bounded byte array
			// constructed inside a no-argument factory with no access to plugin state.
			for (var insn : factory.instructions) {
				if (insn.getOpcode() < 0 || AsmInsnUtil.isConstIntValue(insn)) continue;
				switch (insn.getOpcode()) {
					case DUP, BASTORE, ARETURN -> {}
					case NEWARRAY -> {
						var count = insn.getPrevious();
						if (((IntInsnNode) insn).operand != T_BYTE || count == null ||
								!AsmInsnUtil.isConstIntValue(count) ||
								Integer.compareUnsigned(AsmInsnUtil.getConstIntValue(count), 256) > 0)
							return Optional.empty();
					}
					case INVOKESTATIC -> {
						if (!safeDecoder((MethodInsnNode) insn)) return Optional.empty();
					}
					default -> { return Optional.empty(); }
				}
			}
			var vm = new ColdSpotVm(decoders::get, new ColdConfig(12000, 3, 256, false), false);
			var result = vm.analyzeMethod(owner, factory);
			if (!result.truncatedByBudget() && result.returnValue() instanceof ColdValue.ObjectRef ref &&
					result.finalHeap().getObject(ref.heapId()) instanceof HeapObject.HeapString text)
				return Optional.of(text.value());
		} catch (RuntimeException ignored) {
			// A malformed candidate must not prevent the other flow passes from running.
		}
		return Optional.empty();
	}

	private boolean safeDecoder(MethodInsnNode call) {
		if (call.itf || !"([BI)Ljava/lang/String;".equals(call.desc)) return false;
		ClassNode target = decoders.get(call.owner);
		if (target == null) {
			if (decoders.size() >= 4) return false;
			target = resolver.resolve(call.owner);
			if (target == null) return false;
			if (target.methods.stream().anyMatch(m -> "<clinit>".equals(m.name))) return false;
			decoders.put(call.owner, target);
		}
		for (var method : target.methods) {
			if (!method.name.equals(call.name) || !method.desc.equals(call.desc) || !eligible(method)) continue;
			for (var insn : method.instructions) {
				if (insn.getOpcode() < 0 || AsmInsnUtil.isConstIntValue(insn)) continue;
				switch (insn.getOpcode()) {
					case ALOAD, ILOAD, ISTORE, IINC, ARRAYLENGTH, DUP, DUP2, BALOAD, BASTORE,
							IADD, ISUB, IMUL, IXOR, IAND, IOR, ISHL, ISHR, IUSHR, I2B,
							IF_ICMPGE, IF_ICMPLT, GOTO, ARETURN -> {}
					case INVOKESTATIC -> {
						if (!rotation((MethodInsnNode) insn)) return false;
					}
					case GETSTATIC -> {
						var field = (FieldInsnNode) insn;
						if (!"java/nio/charset/StandardCharsets".equals(field.owner) || !"UTF_8".equals(field.name) ||
								!"Ljava/nio/charset/Charset;".equals(field.desc)) return false;
					}
					case NEW -> {
						if (!"java/lang/String".equals(((TypeInsnNode) insn).desc)) return false;
					}
					case INVOKESPECIAL -> {
						var init = (MethodInsnNode) insn;
						if (!"java/lang/String".equals(init.owner) || !"<init>".equals(init.name) ||
								!"([BLjava/nio/charset/Charset;)V".equals(init.desc)) return false;
					}
					default -> { return false; }
				}
			}
			return true;
		}
		return false;
	}
}
