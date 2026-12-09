package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Single method activation frame on the ColdSpot call stack.
 */
final class Frame {
	final ClassNode owner;
	final MethodNode method;
	final ColdValue[] locals;
	final List<ColdValue> stack;
	final Map<LabelNode, Integer> labelIndices;
	final int heapWaterMark;
	boolean hasSideEffects;
	int pc;

	Frame(@Nonnull ClassNode owner, @Nonnull MethodNode method, @Nonnull ColdValue[] locals, int heapWaterMark) {
		this.owner = owner;
		this.method = method;
		this.locals = locals;
		this.stack = new ArrayList<>(Math.max(4, method.maxStack));
		this.labelIndices = buildLabelIndex(method);
		this.heapWaterMark = heapWaterMark;
		this.hasSideEffects = false;
		this.pc = 0;
	}

	private Frame(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nonnull ColdValue[] locals,
			@Nonnull List<ColdValue> stack,
			@Nonnull Map<LabelNode, Integer> labelIndices,
			int heapWaterMark,
			boolean hasSideEffects,
			int pc
	) {
		this.owner = owner;
		this.method = method;
		this.locals = locals;
		this.stack = stack;
		this.labelIndices = labelIndices;
		this.heapWaterMark = heapWaterMark;
		this.hasSideEffects = hasSideEffects;
		this.pc = pc;
	}

	@Nonnull
	Frame copy() {
		return new Frame(
				owner,
				method,
				Arrays.copyOf(locals, locals.length),
				new ArrayList<>(stack),
				labelIndices,
				heapWaterMark,
				hasSideEffects,
				pc
		);
	}

	void push(@Nonnull ColdValue value) {
		stack.add(value);
	}

	@Nonnull
	ColdValue pop() {
		if (stack.isEmpty()) {
			return new ColdValue.UnknownValue(ValueKind.INT, null, Provenance.EMPTY);
		}
		return stack.remove(stack.size() - 1);
	}

	@Nonnull
	ColdValue peek() {
		return stack.get(stack.size() - 1);
	}

	@Nonnull
	InstructionSite currentSite() {
		return new InstructionSite(owner.name, method.name, method.desc, pc);
	}

	int indexOf(@Nonnull LabelNode label) {
		Integer idx = labelIndices.get(label);
		if (idx == null) {
			throw new IllegalStateException("Label not found in " + owner.name + "." + method.name + method.desc);
		}
		return idx;
	}

	@Nonnull
	private static Map<LabelNode, Integer> buildLabelIndex(@Nonnull MethodNode method) {
		int size = method.instructions.size();
		Map<LabelNode, Integer> map = new HashMap<>();
		for (int i = 0; i < size; i++) {
			AbstractInsnNode insn = method.instructions.get(i);
			if (insn instanceof LabelNode label) {
				map.put(label, i);
			}
		}
		return map;
	}
}
