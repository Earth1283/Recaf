package software.coley.coldspot.vm;

import jakarta.annotation.Nullable;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;

import java.util.ArrayList;
import java.util.List;

/** Models selected standard bootstraps as data. No bootstrap or method handle is linked on the host. */
final class DynamicLinkage {
	private DynamicLinkage() {}

	/** A null result means that linking or invoking the site may run arbitrary code. */
	@Nullable
	static ColdValue invoke(InvokeDynamicInsnNode site, Type[] types, List<ColdValue> args, ColdHeap heap, Provenance p) {
		if (site.bsm.getTag() != Opcodes.H_INVOKESTATIC) return null;
		String owner = site.bsm.getOwner();
		String name = site.bsm.getName();
		Type ret = Type.getReturnType(site.desc);
		if (owner.equals("java/lang/invoke/StringConcatFactory") && ret.getDescriptor().equals("Ljava/lang/String;")) {
			String recipe;
			int constant;
			if (name.equals("makeConcat") && site.bsmArgs.length == 0) {
				recipe = "\1".repeat(args.size());
				constant = 0;
			} else if (name.equals("makeConcatWithConstants") && site.bsmArgs.length > 0 && site.bsmArgs[0] instanceof String s) {
				recipe = s;
				constant = 1;
			} else return null;
			StringBuilder buffer = new StringBuilder();
			int next = 0;
			boolean unknown = false;
			for (int i = 0; i < recipe.length(); i++) {
				char token = recipe.charAt(i);
				if (token == 1) {
					if (next >= args.size()) return null;
					ColdValue arg = args.get(next);
					Type type = types[next++];
					// Concatenation uses Object.toString for arrays, including char[].
					if (type.getSort() == Type.ARRAY && !(arg instanceof ColdValue.NullRef)) return null;
					String rendered = arg instanceof ColdValue.NullRef ? "null" : JdkShims.renderAsString(arg, type, heap);
					if (rendered == null) {
						// Object.toString can have effects. Only primitive and String conversions are intrinsic.
						if (type.getSort() >= Type.ARRAY && !type.getDescriptor().equals("Ljava/lang/String;")) return null;
						unknown = true;
					} else buffer.append(rendered);
				} else if (token == 2) {
					if (constant >= site.bsmArgs.length) return null;
					Object value = site.bsmArgs[constant++];
					if (!(value instanceof String || value instanceof Number)) return null;
					buffer.append(value);
				} else buffer.append(token);
				if (buffer.length() > ColdHeap.MAX_ELEMENTS) throw ExecutionLimit.INSTANCE;
			}
			if (next != args.size() || constant != site.bsmArgs.length) return null;
			if (unknown) return new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", true, p);
			return new ColdValue.ObjectRef(heap.newString(buffer.toString()).id(), "java/lang/String", p);
		}
		if (owner.equals("java/lang/invoke/LambdaMetafactory") && (name.equals("metafactory") || name.equals("altMetafactory"))
				&& ret.getSort() == Type.OBJECT && site.bsmArgs.length >= 3 && site.bsmArgs[0] instanceof Type sam
				&& sam.getSort() == Type.METHOD && site.bsmArgs[1] instanceof Handle target && site.bsmArgs[2] instanceof Type) {
			var lambda = heap.newLambda(site.name, sam.getDescriptor(), target, args);
			return new ColdValue.ObjectRef(lambda.id(), ret.getInternalName(), p);
		}
		return null;
	}

	/** Map a SAM invocation to its implementation if no boxing, casts or result adaptation are needed. */
	@Nullable
	static DirectCall directCall(HeapObject object, MethodInsnNode sam, List<ColdValue> args) {
		Handle target;
		List<ColdValue> captures;
		if (object instanceof HeapObject.HeapLambda lambda) {
			if (!lambda.name().equals(sam.name) || !lambda.descriptor().equals(sam.desc)) return null;
			captures = lambda.captures();
			target = lambda.implementation();
		} else if (object instanceof HeapObject.HeapHandle handle && sam.owner.equals("java/lang/invoke/MethodHandle")
				&& (sam.name.equals("invokeExact") || sam.name.equals("invoke"))) {
			captures = List.of();
			target = handle.target();
		} else return null;
		int opcode = switch (target.getTag()) {
			case Opcodes.H_INVOKESTATIC -> Opcodes.INVOKESTATIC;
			case Opcodes.H_INVOKESPECIAL -> Opcodes.INVOKESPECIAL;
			case Opcodes.H_INVOKEVIRTUAL -> Opcodes.INVOKEVIRTUAL;
			case Opcodes.H_INVOKEINTERFACE -> Opcodes.INVOKEINTERFACE;
			default -> -1;
		};
		if (opcode < 0 || !Type.getReturnType(sam.desc).equals(Type.getReturnType(target.getDesc()))) return null;
		List<ColdValue> full = new ArrayList<>(captures);
		full.addAll(args);
		Type[] types = Type.getArgumentTypes(target.getDesc());
		int extra = opcode == Opcodes.INVOKESTATIC ? 0 : 1;
		if (types.length + extra != full.size()) return null;
		for (int i = 0; i < types.length; i++) {
			if (ValueKind.fromAsmType(types[i]) != full.get(i + extra).kind()) return null;
		}
		Type[] samTypes = Type.getArgumentTypes(sam.desc);
		for (int i = 0; i < samTypes.length; i++) {
			int impl = captures.size() + i - extra;
			Type expected = impl < 0 ? Type.getObjectType(target.getOwner()) : types[impl];
			if (!samTypes[i].equals(expected)) return null;
		}
		var method = new MethodInsnNode(opcode, target.getOwner(), target.getName(), target.getDesc(), target.isInterface());
		return new DirectCall(method, extra == 0 ? null : full.removeFirst(), full);
	}

	record DirectCall(MethodInsnNode method, @Nullable ColdValue receiver, List<ColdValue> args) {}

	@Nullable
	static ColdValue constant(ConstantDynamic constant, ColdHeap heap, Provenance p) {
		Handle bootstrap = constant.getBootstrapMethod();
		if (bootstrap.getTag() != Opcodes.H_INVOKESTATIC || !bootstrap.getOwner().equals("java/lang/invoke/ConstantBootstraps"))
			return null;
		Type type = Type.getType(constant.getDescriptor());
		int count = constant.getBootstrapMethodArgumentCount();
		return switch (bootstrap.getName()) {
			case "nullConstant" -> count == 0 && type.getSort() >= Type.ARRAY ? new ColdValue.NullRef(p) : null;
			case "primitiveClass" -> {
				String name = constant.getName();
				if (count != 0 || !constant.getDescriptor().equals("Ljava/lang/Class;") || name.length() != 1
						|| !"VZBCSIJFD".contains(name)) yield null;
				yield new ColdValue.ObjectRef(heap.classToken(Type.getType(name)).id(), "java/lang/Class", p);
			}
			case "explicitCast" -> {
				if (count != 1) yield null;
				Object arg = constant.getBootstrapMethodArgument(0);
				if (arg instanceof String s && type.getDescriptor().equals("Ljava/lang/String;"))
					yield new ColdValue.ObjectRef(heap.internString(s).id(), "java/lang/String", p);
				if (!(arg instanceof Number n)) yield null;
				yield switch (type.getSort()) {
					case Type.INT, Type.CHAR, Type.SHORT, Type.BYTE, Type.BOOLEAN ->
							ColdValue.narrow(new ColdValue.ConcreteInt(n.intValue(), p), type.getDescriptor());
					case Type.LONG -> new ColdValue.ConcreteLong(n.longValue(), p);
					case Type.FLOAT -> new ColdValue.ConcreteFloat(n.floatValue(), p);
					case Type.DOUBLE -> new ColdValue.ConcreteDouble(n.doubleValue(), p);
					default -> null;
				};
			}
			default -> null;
		};
	}
}
