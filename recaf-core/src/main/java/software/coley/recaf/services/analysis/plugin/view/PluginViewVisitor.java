package software.coley.recaf.services.analysis.plugin.view;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LocalVariableNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.recaf.RecafConstants;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.bytecode.LocalVariableCopies;

import java.util.BitSet;
import java.util.List;
import java.util.Map;

/**
 * Adds what the plugin view shows to a class: parameter names for methods without a variable table, and note
 * annotations that {@link NoteMarker#rewrite(String)} turns into comments.
 * <p>
 * A parameter is only named when its slot is never assigned another value. Optimized code reuses slots for other values, and one
 * name for the whole method would then be wrong.
 * <p>
 * Only methods that get something added are wrapped. ASM copies the others as they are, which is much faster.
 */
final class PluginViewVisitor extends ClassVisitor {
	private final PluginNotes notes;
	private final Map<String, String[]> parameterNames;

	/**
	 * @param notes
	 * 		Notes to add.
	 * @param parameterNames
	 * 		Parameter names to add, per method keyed by {@link PluginNotes#key(String, String)}.
	 * @param cv
	 * 		Visitor to write to.
	 */
	PluginViewVisitor(@Nonnull PluginNotes notes, @Nonnull Map<String, String[]> parameterNames, @Nonnull ClassVisitor cv) {
		super(RecafConstants.getAsmVersion(), cv);
		this.notes = notes;
		this.parameterNames = parameterNames;
	}

	@Override
	public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
		super.visit(version, access, name, signature, superName, interfaces);
		addNote(notes.classLines(), (descriptor, visible) -> super.visitAnnotation(descriptor, visible));
	}

	@Override
	public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
		FieldVisitor fv = super.visitField(access, name, descriptor, signature, value);
		List<String> lines = notes.fieldLines().get(PluginNotes.key(name, descriptor));
		if (fv != null && lines != null)
			addNote(lines, fv::visitAnnotation);
		return fv;
	}

	@Override
	public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
		MethodVisitor output = super.visitMethod(access, name, descriptor, signature, exceptions);
		String key = PluginNotes.key(name, descriptor);
		List<String> lines = notes.methodLines().get(key);
		String[] names = parameterNames.get(key);
		if (output == null || (lines == null && names == null))
			return output;
		// Returning the writer directly lets ASM copy the original method over any added notes.
		return new MethodNode(api, access, name, descriptor, signature, exceptions) {
			@Override
			public void visitEnd() {
				if (lines != null)
					addNote(lines, this::visitAnnotation);
				if (names != null && instructions.size() > 0 && localVariables.isEmpty())
					nameParameters(this, names);
				accept(output);
			}
		};
	}

	private static void addNote(@Nonnull List<String> lines, @Nonnull AnnotationSink sink) {
		if (lines.isEmpty())
			return;
		AnnotationVisitor av = sink.visit(NoteMarker.DESCRIPTOR, true);
		if (av != null) {
			av.visit("value", NoteMarker.encode(lines));
			av.visitEnd();
		}
	}

	private interface AnnotationSink {
		AnnotationVisitor visit(String descriptor, boolean visible);
	}

	private static void nameParameters(MethodNode method, String[] names) {
		var copies = LocalVariableCopies.selfCopies(method.instructions);
		BitSet written = new BitSet();
		for (var insn : method.instructions) {
			if (insn instanceof VarInsnNode var && AsmInsnUtil.isVarStore(var.getOpcode()) && !copies.contains(var))
				written.set(var.var, var.var + AsmInsnUtil.getSizeConsumed(var));
			else if (insn instanceof IincInsnNode increment)
				written.set(increment.var);
		}

		LabelNode start = new LabelNode(), end = new LabelNode();
		int slot = (method.access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
		Type[] arguments = Type.getArgumentTypes(method.desc);
		for (int i = 0; i < arguments.length && i < names.length; i++) {
			int size = arguments[i].getSize();
			if (names[i] != null && !written.get(slot) && (size == 1 || !written.get(slot + 1)))
				method.localVariables.add(new LocalVariableNode(names[i], arguments[i].getDescriptor(), null, start, end, slot));
			slot += size;
		}
		if (!method.localVariables.isEmpty()) {
			method.instructions.insert(start);
			method.instructions.add(end);
		}
	}
}
