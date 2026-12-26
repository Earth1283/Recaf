package software.coley.coldspot.program;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.vm.ClassHierarchy;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

import static org.objectweb.asm.Opcodes.*;

/** Syntactic reachability is independent of how many paths the VM could enumerate. */
final class ProgramIndex {
	final Map<String, ClassNode> classes = new LinkedHashMap<>();
	final Map<MethodKey, MethodNode> methods = new LinkedHashMap<>();
	final Map<MethodKey, Set<MethodKey>> calls = new HashMap<>();
	final Map<MethodKey, Set<FieldKey>> fields = new HashMap<>();
	final Set<FieldKey> mutated = new HashSet<>();
	final Set<MethodKey> indirect = new HashSet<>();
	final Set<MethodKey> roots = new LinkedHashSet<>();
	final Set<MethodKey> internal = new LinkedHashSet<>();
	final Set<MethodKey> initializedFrom = new HashSet<>();
	final BooleanSupplier cancelled;
	private final ClassHierarchy hierarchy = new ClassHierarchy(classes::get);
	private final Map<String, Set<MethodKey>> virtualMethods = new HashMap<>();
	private final Set<String> reflectiveClasses = new HashSet<>();
	private boolean reflectiveAccess;

	ProgramIndex(Collection<ClassNode> program, Set<MethodKey> explicitRoots, BooleanSupplier cancelled) {
		this.cancelled = cancelled;
		for (ClassNode cn : program) {
			checkCancellation();
			classes.put(cn.name, cn);
			for (MethodNode method : cn.methods) {
				MethodKey key = new MethodKey(cn.name, method.name, method.desc);
				methods.put(key, method);
				if (explicitRoots != null && (method.access & (ACC_STATIC | ACC_PRIVATE)) == 0 && !method.name.startsWith("<"))
					virtualMethods.computeIfAbsent(method.name + method.desc, ignored -> new HashSet<>()).add(key);
			}
		}
		for (var entry : methods.entrySet()) {
			checkCancellation();
			MethodKey key = entry.getKey();
			MethodNode method = entry.getValue();
			if (method.instructions == null) continue;
			for (AbstractInsnNode insn : method.instructions) {
				if (insn instanceof MethodInsnNode call) {
					method(key, call.owner, call.name, call.desc, call.getOpcode(), false);
				} else if (insn instanceof FieldInsnNode access) {
					field(key, access.owner, access.name, access.desc, access.getOpcode(), false);
				} else if (insn instanceof InvokeDynamicInsnNode indy) {
					constant(key, indy.bsm);
					for (Object arg : indy.bsmArgs) constant(key, arg);
				} else if (insn instanceof LdcInsnNode ldc) {
					constant(key, ldc.cst);
				} else if (insn instanceof TypeInsnNode type && type.getOpcode() == NEW) {
					initialize(key, type.desc);
				}
			}
		}
		for (var entry : methods.entrySet()) {
			MethodKey key = entry.getKey();
			MethodNode method = entry.getValue();
			boolean root = explicitRoots == null ? openRoot(key, method) : explicitRoots.contains(key);
			if ("<clinit>".equals(key.name())) {
				// Even a retained class with no directly reachable methods can be initialized by a subclass.
				root = true;
				initializedFrom.add(key);
			}
			if (root) roots.add(key);
			else internal.add(key);
		}
		// Static reads and arguments within the initialization chain can observe partial values.
		traverse(new ArrayDeque<>(initializedFrom), initializedFrom);
	}

	void checkCancellation() {
		if (cancelled.getAsBoolean()) throw new CancellationException();
	}

	private boolean openRoot(MethodKey key, MethodNode method) {
		if (reflectiveAccess || reflectiveClasses.contains(key.owner())) return true;
		if ((method.access & (ACC_PUBLIC | ACC_PROTECTED | ACC_NATIVE)) != 0) return true;
		if (key.name().startsWith("<") || key.name().equals("main") || key.name().equals("$deserializeLambda$")) return true;
		if (method.visibleAnnotations != null || method.invisibleAnnotations != null) return true;
		if (switch (key.name()) {
			case "readObject", "writeObject", "readResolve", "writeReplace", "readObjectNoData" -> true;
			default -> false;
		}) return true;
		return (method.access & (ACC_PRIVATE | ACC_STATIC)) == 0;
	}

	private void initialize(MethodKey caller, String owner) {
		if (!classes.containsKey(owner)) return;
		MethodKey init = new MethodKey(owner, "<clinit>", "()V");
		if (methods.containsKey(init)) edge(caller, init);
	}

	private void edge(MethodKey caller, MethodKey target) {
		calls.computeIfAbsent(caller, ignored -> new LinkedHashSet<>()).add(target);
	}

	private void method(MethodKey caller, String owner, String name, String desc, int opcode, boolean handle) {
		if ((owner.equals("java/lang/Class") && (name.startsWith("getDeclared") || name.startsWith("getMethod")
				|| name.startsWith("getField"))) || (owner.equals("java/lang/invoke/MethodHandles$Lookup") &&
				(name.startsWith("find") || name.startsWith("unreflect")))) {
			reflectiveClasses.add(caller.owner());
			reflectiveAccess = true;
		}
		if (!virtualMethods.isEmpty() && (opcode == INVOKEVIRTUAL || opcode == INVOKEINTERFACE)) {
			// With explicit roots, retain override candidates even when an external supertype is missing.
			for (MethodKey target : virtualMethods.getOrDefault(name + desc, Set.of())) {
				if (!Boolean.FALSE.equals(hierarchy.isAssignable(target.owner(), owner))) {
					edge(caller, target);
					indirect.add(target);
				}
			}
		}
		if (!classes.containsKey(owner)) return;
		MethodKey key = new MethodKey(owner, name, desc);
		if (!methods.containsKey(key)) {
			var resolved = hierarchy.resolveMethod(owner, name, desc);
			if (resolved == null) return;
			key = new MethodKey(resolved.owner().name, name, desc);
		}
		edge(caller, key);
		if (handle) indirect.add(key);
		if (opcode == INVOKESTATIC) initialize(caller, key.owner());
	}

	private void field(MethodKey caller, String owner, String name, String desc, int opcode, boolean handle) {
		if (opcode != GETSTATIC && opcode != PUTSTATIC) return;
		var resolved = hierarchy.resolveField(owner, name, desc);
		if (resolved == null) return;
		FieldKey key = new FieldKey(resolved.owner().name, name, desc);
		boolean initWrite = !handle && opcode == PUTSTATIC && caller.name().equals("<clinit>")
				&& caller.owner().equals(key.owner()) && owner.equals(key.owner());
		if (!initWrite) {
			// Keep actual reads, including reads within the field's own initializer, and external writes.
			fields.computeIfAbsent(caller, ignored -> new HashSet<>()).add(key);
			if (opcode == PUTSTATIC) mutated.add(key);
		}
		initialize(caller, key.owner());
	}

	private void constant(MethodKey caller, Object constant) {
		if (constant instanceof Handle handle) {
			int op = switch (handle.getTag()) {
				case H_GETSTATIC -> GETSTATIC;
				case H_PUTSTATIC -> PUTSTATIC;
				case H_INVOKESTATIC -> INVOKESTATIC;
				case H_INVOKEINTERFACE -> INVOKEINTERFACE;
				case H_INVOKEVIRTUAL -> INVOKEVIRTUAL;
				case H_INVOKESPECIAL, H_NEWINVOKESPECIAL -> INVOKESPECIAL;
				default -> -1;
			};
			if (op == GETSTATIC || op == PUTSTATIC)
				field(caller, handle.getOwner(), handle.getName(), handle.getDesc(), op, true);
			else if (op >= 0)
				method(caller, handle.getOwner(), handle.getName(), handle.getDesc(), op, true);
		} else if (constant instanceof ConstantDynamic dynamic) {
			constant(caller, dynamic.getBootstrapMethod());
			for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++)
				constant(caller, dynamic.getBootstrapMethodArgument(i));
		}
	}

	Set<MethodKey> reachable() {
		Set<MethodKey> live = new LinkedHashSet<>(roots);
		traverse(new ArrayDeque<>(roots), live);
		return live;
	}

	private void traverse(ArrayDeque<MethodKey> queue, Set<MethodKey> live) {
		while (!queue.isEmpty()) {
			checkCancellation();
			for (MethodKey target : calls.getOrDefault(queue.remove(), Set.of()))
				if (live.add(target)) queue.add(target);
		}
	}

	Set<FieldKey> deadFields(Set<MethodKey> reachable) {
		if (reflectiveAccess) return Set.of();
		Set<FieldKey> live = new HashSet<>();
		for (MethodKey key : reachable) live.addAll(fields.getOrDefault(key, Set.of()));
		Set<FieldKey> dead = new LinkedHashSet<>();
		for (ClassNode cn : classes.values()) {
			for (FieldNode field : cn.fields) {
				if ((field.access & (ACC_STATIC | ACC_PRIVATE | ACC_VOLATILE)) != (ACC_STATIC | ACC_PRIVATE)
						|| field.visibleAnnotations != null || field.invisibleAnnotations != null
						|| field.name.equals("serialVersionUID") || field.name.equals("serialPersistentFields")) continue;
				FieldKey key = new FieldKey(cn.name, field.name, field.desc);
				if (!live.contains(key)) dead.add(key);
			}
		}
		return dead;
	}
}
