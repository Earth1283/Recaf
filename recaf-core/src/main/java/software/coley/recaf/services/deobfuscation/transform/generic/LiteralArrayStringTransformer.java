package software.coley.recaf.services.deobfuscation.transform.generic;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.Dependent;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableAnnotationNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.transform.ClassTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformerContext;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Collapses temporary byte/char array initialization into a literal backing a fresh String. */
@Dependent
public class LiteralArrayStringTransformer implements JvmClassTransformer {
	private static final String STRING = "java/lang/String";
	private static final String STANDARD_CHARSETS = "java/nio/charset/StandardCharsets";
	private static final String CHARSET_DESC = "Ljava/nio/charset/Charset;";
	// A classfile UTF-8 entry has room for up to 65535 bytes, at most three per UTF-16 code unit.
	private static final int MAX_LITERAL_LENGTH = 65535 / 3;

	@Override
	public void transform(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace,
	                      @Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle bundle,
	                      @Nonnull JvmClassInfo initialClassState) {
		ClassNode node = context.getNode(bundle, initialClassState);
		int version = node.version & 0xffff;
		if (version == V1_6 && node.methods.stream().anyMatch(AsmInsnUtil::hasLegacySubroutine))
			return;
		boolean changed = false;
		for (MethodNode method : node.methods)
			changed |= simplify(method, version);
		if (changed) {
			context.setRecomputeFrames(node.name);
			context.setNode(bundle, initialClassState, node);
		}
	}

	private static boolean simplify(MethodNode method, int version) {
		InsnList instructions = method.instructions;
		List<StringArray> matches = new ArrayList<>();
		boolean hasScratch = false;
		for (AbstractInsnNode insn : instructions) {
			if (!(insn instanceof IntInsnNode array) || array.getOpcode() != NEWARRAY)
				continue;
			StringArray match = match(array, version >= V1_7 && method.maxStack < 65535);
			if (match != null) {
				matches.add(match);
				hasScratch |= match.scratch() != null;
			}
		}
		if (matches.isEmpty())
			return false;

		Map<Integer, Integer> uses = hasScratch ? scratchUses(method, matches) : Map.of();
		boolean changed = false;
		boolean needsExtraStack = false;
		for (StringArray match : matches) {
			Scratch scratch = match.scratch();
			if (scratch != null) {
				if (uses.getOrDefault(scratch.slot(), -1) != 0)
					continue;
				removeRange(instructions, scratch.start(), scratch.end());
			}
			MethodInsnNode constructor = match.constructor();
			removeRange(instructions, match.input(), constructor);
			instructions.insertBefore(constructor, new LdcInsnNode(match.literal()));
			if (match.useRuntimeCharset()) {
				// ISO-8859-1 maps all byte values exactly. String(byte[]) still picks the target runtime's default.
				instructions.insertBefore(constructor, new FieldInsnNode(GETSTATIC, STANDARD_CHARSETS, "ISO_8859_1", CHARSET_DESC));
				instructions.insertBefore(constructor, new MethodInsnNode(INVOKEVIRTUAL, STRING, "getBytes",
						"(" + CHARSET_DESC + ")[B", false));
				needsExtraStack = true;
			} else {
				constructor.desc = "(Ljava/lang/String;)V";
			}
			changed = true;
		}
		if (needsExtraStack)
			method.maxStack++;
		return changed;
	}

	private static void removeRange(InsnList instructions, AbstractInsnNode start, AbstractInsnNode end) {
		for (AbstractInsnNode insn = start; insn != end; ) {
			AbstractInsnNode next = insn.getNext();
			instructions.remove(insn);
			insn = next;
		}
	}

	private static Map<Integer, Integer> scratchUses(MethodNode method, List<StringArray> matches) {
		// A scratch slot can be reused across matched strings. Reject any other reference to it,
		// including references from exception handlers and debugging information.
		Map<Integer, Integer> uses = new HashMap<>();
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof VarInsnNode var)
				uses.merge(var.var, 1, Integer::sum);
			else if (insn instanceof IincInsnNode inc)
				uses.merge(inc.var, 1, Integer::sum);
		}
		if (method.localVariables != null)
			method.localVariables.forEach(var -> uses.remove(var.index));
		excludeAnnotatedLocals(uses, method.visibleLocalVariableAnnotations);
		excludeAnnotatedLocals(uses, method.invisibleLocalVariableAnnotations);
		for (StringArray match : matches) {
			Scratch scratch = match.scratch();
			if (scratch != null)
				uses.computeIfPresent(scratch.slot(), (slot, count) -> count - scratch.uses());
		}
		return uses;
	}

	private static void excludeAnnotatedLocals(Map<Integer, Integer> uses, List<LocalVariableAnnotationNode> annotations) {
		if (annotations != null)
			annotations.forEach(annotation -> annotation.index.forEach(uses::remove));
	}

	@Nullable
	private static StringArray match(IntInsnNode array, boolean canEncode) {
		if ((array.operand != T_CHAR && array.operand != T_BYTE) ||
				array.visibleTypeAnnotations != null || array.invisibleTypeAnnotations != null)
			return null;
		boolean bytes = array.operand == T_BYTE;
		AbstractInsnNode length = array.getPrevious();
		Integer size = readInt(length);
		if (size == null || size < 0 || size > MAX_LITERAL_LENGTH)
			return null;
		AbstractInsnNode next = array.getNext();
		int slot = next instanceof VarInsnNode store && store.getOpcode() == ASTORE ? store.var : -1;
		AbstractInsnNode firstStore = slot < 0 ? next : next.getNext();
		AbstractInsnNode cursor = firstStore;
		int stores = 0;
		// Match one uninterrupted run. Labels, branches and other array uses invalidate the match.
		while (isArrayCopy(cursor, slot)) {
			AbstractInsnNode indexInsn = cursor.getNext();
			Integer index = readInt(indexInsn);
			if (index == null || index < 0 || index >= size)
				return null;
			AbstractInsnNode valueInsn = indexInsn.getNext();
			if (readInt(valueInsn) == null || valueInsn.getNext() == null ||
					valueInsn.getNext().getOpcode() != (bytes ? BASTORE : CASTORE))
				return null;
			cursor = valueInsn.getNext().getNext();
			stores++;
		}

		Scratch scratch = null;
		AbstractInsnNode input = length;
		if (slot >= 0) {
			if (!isNewString(cursor) || !hasOpcode(cursor.getNext(), DUP) || !isLoad(cursor.getNext().getNext(), slot))
				return null;
			scratch = new Scratch(length, cursor, slot, stores + 2);
			input = cursor.getNext().getNext();
			cursor = input.getNext();
		} else {
			AbstractInsnNode dup = length.getPrevious();
			if (!hasOpcode(dup, DUP) || !isNewString(dup.getPrevious()))
				return null;
		}

		FieldInsnNode charsetField = bytes && cursor instanceof FieldInsnNode field ? field : null;
		Charset charset = charsetField == null ? null : standardCharset(charsetField);
		if (charsetField != null && charset == null)
			return null;
		if (charsetField != null)
			cursor = charsetField.getNext();
		String descriptor = bytes ? (charset == null ? "([B)V" : "([B" + CHARSET_DESC + ")V") : "([C)V";
		if (!(cursor instanceof MethodInsnNode constructor) || constructor.getOpcode() != INVOKESPECIAL ||
				constructor.itf || !STRING.equals(constructor.owner) || !"<init>".equals(constructor.name) ||
				!descriptor.equals(constructor.desc))
			return null;
		boolean useRuntimeCharset = bytes && charset == null;
		if (useRuntimeCharset && !canEncode)
			return null;

		char[] contents = new char[size];
		cursor = firstStore;
		for (int i = 0; i < stores; i++) {
			AbstractInsnNode index = cursor.getNext();
			AbstractInsnNode value = index.getNext();
			// The JVM narrows the value on store. Later writes to the same index take precedence.
			int element = AsmInsnUtil.getConstIntValue(value);
			contents[AsmInsnUtil.getConstIntValue(index)] = (char) (bytes ? element & 0xff : element);
			cursor = value.getNext().getNext();
		}

		String literal = new String(contents);
		if (charset != null) {
			byte[] raw = literal.getBytes(StandardCharsets.ISO_8859_1);
			literal = new String(raw, charset);
			// Only fold valid input. Replacement of malformed byte sequences belongs to the target JVM.
			if (!Arrays.equals(raw, literal.getBytes(charset)))
				return null;
		}
		return new StringArray(input, constructor, scratch, literal, useRuntimeCharset);
	}

	@Nullable
	private static Charset standardCharset(FieldInsnNode field) {
		if (field.getOpcode() != GETSTATIC || !STANDARD_CHARSETS.equals(field.owner) || !CHARSET_DESC.equals(field.desc))
			return null;
		return switch (field.name) {
			case "ISO_8859_1" -> StandardCharsets.ISO_8859_1;
			case "US_ASCII" -> StandardCharsets.US_ASCII;
			case "UTF_8" -> StandardCharsets.UTF_8;
			case "UTF_16BE" -> StandardCharsets.UTF_16BE;
			case "UTF_16LE" -> StandardCharsets.UTF_16LE;
			default -> null;
		};
	}

	private static boolean isNewString(@Nullable AbstractInsnNode insn) {
		return insn instanceof TypeInsnNode type && type.getOpcode() == NEW && STRING.equals(type.desc);
	}

	private static boolean hasOpcode(@Nullable AbstractInsnNode insn, int opcode) {
		return insn != null && insn.getOpcode() == opcode;
	}

	private static boolean isArrayCopy(@Nullable AbstractInsnNode insn, int slot) {
		return slot < 0 ? hasOpcode(insn, DUP) : isLoad(insn, slot);
	}

	private static boolean isLoad(@Nullable AbstractInsnNode insn, int slot) {
		return insn instanceof VarInsnNode load && load.getOpcode() == ALOAD && load.var == slot;
	}

	@Nullable
	private static Integer readInt(@Nullable AbstractInsnNode insn) {
		return insn != null && AsmInsnUtil.isConstIntValue(insn) ? AsmInsnUtil.getConstIntValue(insn) : null;
	}

	private record Scratch(AbstractInsnNode start, AbstractInsnNode end, int slot, int uses) {}

	private record StringArray(AbstractInsnNode input, MethodInsnNode constructor, @Nullable Scratch scratch,
	                           String literal, boolean useRuntimeCharset) {}

	@Nonnull
	@Override
	public String identifier() {
		return "peephole.data.literalarraystring";
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedPredecessors() {
		return Set.of(OpaqueConstantFoldingTransformer.class, DeadCodeRemovingTransformer.class);
	}

	@Nonnull
	@Override
	public String beforeExample() {
		return "byte[] data = new byte[2];\ndata[1] = 105;\ndata[0] = 72;\nreturn new String(data);";
	}

	@Nonnull
	@Override
	public String afterExample() {
		return "return new String(\"Hi\".getBytes(StandardCharsets.ISO_8859_1));";
	}
}
