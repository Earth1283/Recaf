package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Single method activation frame on the ColdSpot call stack.
 */
final class Frame {
	final ClassNode owner;
	final MethodNode method;
	final ColdValue[] locals;
	final List<ColdValue> stack;
	final List<Integer> stackLocalOrigins;
	final int heapWaterMark;
	boolean hasSideEffects;
	int pc;

	Frame(@Nonnull ClassNode owner, @Nonnull MethodNode method, @Nonnull ColdValue[] locals, int heapWaterMark) {
		this.owner = owner;
		this.method = method;
		this.locals = locals;
		this.stack = new ArrayList<>(Math.clamp(method.maxStack, 4, 128));
		this.stackLocalOrigins = new ArrayList<>(Math.clamp(method.maxStack, 4, 128));
		this.heapWaterMark = heapWaterMark;
		this.hasSideEffects = (method.access & Opcodes.ACC_SYNCHRONIZED) != 0;
		this.pc = 0;
	}

	private Frame(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nonnull ColdValue[] locals,
			@Nonnull List<ColdValue> stack,
			@Nonnull List<Integer> stackLocalOrigins,
			int heapWaterMark,
			boolean hasSideEffects,
			int pc
	) {
		this.owner = owner;
		this.method = method;
		this.locals = locals;
		this.stack = stack;
		this.stackLocalOrigins = stackLocalOrigins;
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
				new ArrayList<>(stackLocalOrigins),
				heapWaterMark,
				hasSideEffects,
				pc
		);
	}

	void push(@Nonnull ColdValue value) {
		push(value, -1);
	}

	void clearStack() {
		stack.clear();
		stackLocalOrigins.clear();
	}

	void push(@Nonnull ColdValue value, int localOrigin) {
		stack.add(value);
		stackLocalOrigins.add(localOrigin);
	}

	@Nonnull
	ColdValue pop() {
		if (stack.isEmpty()) {
			throw ExecutionLimit.INSTANCE;
		}
		int last = stack.size() - 1;
		stackLocalOrigins.remove(last);
		return stack.remove(last);
	}

	int peekOrigin() {
		if (stackLocalOrigins.isEmpty()) {
			return -1;
		}
		return stackLocalOrigins.get(stackLocalOrigins.size() - 1);
	}

	int peekOrigin(int depthFromTop) {
		int idx = stackLocalOrigins.size() - 1 - depthFromTop;
		if (idx < 0 || idx >= stackLocalOrigins.size()) {
			return -1;
		}
		return stackLocalOrigins.get(idx);
	}

	void invalidateLocalOrigin(int slot) {
		for (int i = 0; i < stackLocalOrigins.size(); i++) {
			if (stackLocalOrigins.get(i) == slot) {
				stackLocalOrigins.set(i, -1);
			}
		}
	}

	/** Locate a whole group of values by JVM slots. A category-two value cannot be split. */
	private int startOf(int end, int slots) {
		while (slots > 0) {
			if (end == 0) throw ExecutionLimit.INSTANCE;
			slots -= stack.get(--end).getSize();
		}
		if (slots != 0) throw ExecutionLimit.INSTANCE;
		return end;
	}

	void discard(int slots) {
		int start = startOf(stack.size(), slots);
		while (stack.size() > start) pop();
	}

	void duplicate(int width, int below) {
		int end = stack.size();
		int from = startOf(end, width);
		int to = startOf(from, below);
		// The original values move up by one position after each insertion before the group.
		for (int i = 0; i < end - from; i++) {
			stack.add(to + i, stack.get(from + 2 * i));
			stackLocalOrigins.add(to + i, stackLocalOrigins.get(from + 2 * i));
		}
	}

	void swap() {
		int top = startOf(stack.size(), 1);
		int below = startOf(top, 1);
		Collections.swap(stack, top, below);
		Collections.swap(stackLocalOrigins, top, below);
	}

	@Nonnull
	InstructionSite currentSite() {
		return new InstructionSite(owner.name, method.name, method.desc, pc);
	}

	int indexOf(@Nonnull LabelNode label) {
		// InsnList caches indices until the next edit. Executions never mutate the instruction list.
		int index = method.instructions.indexOf(label);
		if (index < 0 || index >= method.instructions.size() || method.instructions.get(index) != label)
			throw ExecutionLimit.INSTANCE;
		return index;
	}
}
