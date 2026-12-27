package software.coley.recaf.services.decompile.filter;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.info.member.MethodMember;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.workspace.model.Workspace;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Makes bytecode that rethrows an undeclared checked exception expressible in Java source. */
public final class CheckedExceptionRethrow {
	private static final String THROWABLE = "java/lang/Throwable";
	private static final String RETHROW_NAME = "$recafRethrow";
	private static final String CAST_NAME = "$recafExceptionCast";
	private static final String CAST_DESCRIPTOR = "(Ljava/lang/Throwable;)Ljava/lang/Throwable;";
	private static final String RETHROW_DESCRIPTOR = "(Ljava/lang/Throwable;)Ljava/lang/RuntimeException;";
	private static final String RETHROW_SIGNATURE = "<E:Ljava/lang/Throwable;>(Ljava/lang/Throwable;)Ljava/lang/RuntimeException;^TE;";

	private CheckedExceptionRethrow() {}

	/**
	 * @param info
	 * 		Class to pass to Procyon.
	 * @return A decompilation view of the class. Procyon reads both the generic throws signature and its erasure,
	 * so the erased exception entry is omitted from the generated helper's view.
	 */
	public static JvmClassInfo forProcyon(JvmClassInfo info) {
		if (info.getMethods().stream().noneMatch(method -> isRethrowHelper(method.getName(), method.getSignature())))
			return info;
		ClassNode node = new ClassNode();
		info.getClassReader().accept(node, 0);
		for (MethodNode method : node.methods)
			if (isRethrowHelper(method.name, method.signature))
				method.exceptions.remove(THROWABLE);
		ClassWriter writer = new ClassWriter(0);
		node.accept(writer);
		return info.toJvmClassBuilder().adaptFrom(writer.toByteArray()).build();
	}

	static boolean preserve(Workspace workspace, ClassNode node) {
		if ((node.version & 0xFFFF) < V1_8 || (node.access & ACC_INTERFACE) != 0)
			return false;

		Set<String> names = new HashSet<>();
		for (MethodNode method : node.methods)
			names.add(method.name);
		String rethrow = uniqueName(names, RETHROW_NAME);
		boolean restoredLocal = false;
		boolean changed = false;
		for (MethodNode method : node.methods) {
			restoredLocal |= restoreTypedLocal(node.name, method);
			for (var block : method.tryCatchBlocks) {
				if (!THROWABLE.equals(block.type) || block.start == block.handler ||
						!method.instructions.contains(block.start) || !method.instructions.contains(block.end) ||
						!method.instructions.contains(block.handler) ||
						method.instructions.indexOf(block.start) >= method.instructions.indexOf(block.end))
					continue;
				AbstractInsnNode exit = immediateRethrow(block.handler);
				if (exit == null || !hasUndeclaredCheckedCall(workspace, method, block))
					continue;
				method.instructions.insertBefore(exit, new MethodInsnNode(INVOKESTATIC, node.name, rethrow, RETHROW_DESCRIPTOR));
				changed = true;
			}
		}

		if (changed)
			addRethrowMethods(node, rethrow, uniqueName(names, CAST_NAME));
		return changed || restoredLocal;
	}

	private static boolean restoreTypedLocal(String owner, MethodNode method) {
		// An earlier save can omit variable debug data. The generic local type is needed when decompiling the helper again.
		if (!isRethrowHelper(method.name, method.signature))
			return false;
		AbstractInsnNode first = method.instructions.getFirst();
		if (first != null && AsmInsnUtil.isMetaData(first))
			first = AsmInsnUtil.getNextInsn(first);
		if (!(first instanceof VarInsnNode load) || load.getOpcode() != ALOAD || load.var != 0 ||
				!(AsmInsnUtil.getNextInsn(load) instanceof MethodInsnNode cast) || cast.getOpcode() != INVOKESTATIC ||
				!owner.equals(cast.owner) || !cast.name.startsWith(CAST_NAME) || !CAST_DESCRIPTOR.equals(cast.desc) ||
				!(AsmInsnUtil.getNextInsn(cast) instanceof VarInsnNode store) || store.getOpcode() != ASTORE)
			return false;
		if (method.localVariables == null)
			method.localVariables = new ArrayList<>();
		else if (method.localVariables.stream().anyMatch(local -> local.index == store.var))
			return false;
		LabelNode start = new LabelNode(), end = new LabelNode();
		method.instructions.insert(store, start);
		method.instructions.add(end);
		method.localVariables.add(new LocalVariableNode("typedFailure", "Ljava/lang/Throwable;", "TE;", start, end, store.var));
		return true;
	}

	private static boolean isRethrowHelper(String name, String signature) {
		return name.startsWith(RETHROW_NAME) && RETHROW_SIGNATURE.equals(signature);
	}

	private static AbstractInsnNode immediateRethrow(AbstractInsnNode handler) {
		AbstractInsnNode exit = AsmInsnUtil.getNextInsn(handler);
		if (exit instanceof VarInsnNode store && store.getOpcode() == ASTORE) {
			if (!(AsmInsnUtil.getNextInsn(store) instanceof VarInsnNode load) || load.getOpcode() != ALOAD || load.var != store.var)
				return null;
			exit = AsmInsnUtil.getNextInsn(load);
		}
		return exit != null && exit.getOpcode() == ATHROW ? exit : null;
	}

	private static boolean hasUndeclaredCheckedCall(Workspace workspace, MethodNode method, TryCatchBlockNode rethrow) {
		for (AbstractInsnNode insn = rethrow.start.getNext(); insn != rethrow.end; insn = insn.getNext()) {
			if (!(insn instanceof MethodInsnNode call))
				continue;
			MethodMember target = resolve(workspace, call);
			if (target == null)
				continue;
			for (String thrown : target.getThrownTypes()) {
				Set<String> parents = new HashSet<>();
				for (String type = thrown; type != null && parents.add(type); ) {
					JvmClassInfo info = findClass(workspace, type);
					type = info == null ? null : info.getSuperName();
				}
				if (!parents.contains("java/lang/RuntimeException") && !parents.contains("java/lang/Error") &&
						method.exceptions.stream().noneMatch(parents::contains) &&
						firstHandlerFor(method, insn, parents) == rethrow)
					return true;
			}
		}
		return false;
	}

	private static TryCatchBlockNode firstHandlerFor(MethodNode method, AbstractInsnNode insn, Set<String> exceptionTypes) {
		int index = method.instructions.indexOf(insn);
		for (TryCatchBlockNode block : method.tryCatchBlocks) {
			if (block.start == null || block.end == null || block.type != null && !exceptionTypes.contains(block.type))
				continue;
			int start = method.instructions.indexOf(block.start);
			if (start >= 0 && start <= index && index < method.instructions.indexOf(block.end))
				return block;
		}
		return null;
	}

	private static MethodMember resolve(Workspace workspace, MethodInsnNode call) {
		var queue = new ArrayDeque<String>();
		var visited = new HashSet<String>();
		queue.add(call.owner);
		while (!queue.isEmpty()) {
			String owner = queue.removeFirst();
			JvmClassInfo info = visited.add(owner) ? findClass(workspace, owner) : null;
			if (info == null)
				continue;
			MethodMember method = info.getDeclaredMethod(call.name, call.desc);
			if (method != null || call.name.equals("<init>"))
				return method;
			if (info.getSuperName() != null)
				queue.addFirst(info.getSuperName());
			queue.addAll(info.getInterfaces());
		}
		return null;
	}

	private static JvmClassInfo findClass(Workspace workspace, String name) {
		ClassPathNode path = workspace.findJvmClass(name);
		return path == null ? null : path.getValue().asJvmClass();
	}

	private static String uniqueName(Set<String> names, String prefix) {
		String name = prefix;
		for (int suffix = 1; names.contains(name); suffix++)
			name = prefix + suffix;
		return name;
	}

	private static void addRethrowMethods(ClassNode node, String rethrowName, String castName) {
		// The cast erases to Throwable, so the helper rethrows the original object without a runtime type check.
		MethodNode cast = new MethodNode(ACC_PRIVATE | ACC_STATIC, castName, CAST_DESCRIPTOR,
				"<E:Ljava/lang/Throwable;>(Ljava/lang/Throwable;)TE;", null);
		cast.visitVarInsn(ALOAD, 0);
		cast.visitInsn(ARETURN);
		cast.visitMaxs(1, 1);
		node.methods.add(cast);

		MethodNode rethrow = new MethodNode(ACC_PRIVATE | ACC_STATIC, rethrowName, RETHROW_DESCRIPTOR,
				RETHROW_SIGNATURE, new String[]{THROWABLE});
		Label body = new Label(), assigned = new Label(), nonNull = new Label(), end = new Label();
		rethrow.visitLabel(body);
		rethrow.visitVarInsn(ALOAD, 0);
		rethrow.visitMethodInsn(INVOKESTATIC, node.name, castName, CAST_DESCRIPTOR, false);
		rethrow.visitVarInsn(ASTORE, 1);
		rethrow.visitLabel(assigned);
		// Keep the typed local in the decompilation. ATHROW already throws NPE on null.
		rethrow.visitVarInsn(ALOAD, 1);
		rethrow.visitJumpInsn(IFNONNULL, nonNull);
		rethrow.visitTypeInsn(NEW, "java/lang/NullPointerException");
		rethrow.visitInsn(DUP);
		rethrow.visitMethodInsn(INVOKESPECIAL, "java/lang/NullPointerException", "<init>", "()V", false);
		rethrow.visitInsn(ATHROW);
		rethrow.visitLabel(nonNull);
		rethrow.visitFrame(F_APPEND, 1, new Object[]{THROWABLE}, 0, null);
		rethrow.visitVarInsn(ALOAD, 1);
		rethrow.visitInsn(ATHROW);
		rethrow.visitLabel(end);
		rethrow.visitLocalVariable("failure", "Ljava/lang/Throwable;", null, body, end, 0);
		rethrow.visitLocalVariable("typedFailure", "Ljava/lang/Throwable;", "TE;", assigned, end, 1);
		rethrow.visitMaxs(2, 2);
		node.methods.add(rethrow);
	}
}
