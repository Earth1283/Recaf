package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Type;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Pure, sandboxed shims for common JDK methods so ColdSpot can fold string decryptors,
 * math helpers, and array copies without executing untrusted bytecode on the host JVM.
 */
final class JdkShims {
	private JdkShims() {
	}

	/**
	 * Result of a shimmed invocation. {@code value} is {@code null} for {@code void} methods.
	 */
	record ShimResult(@Nullable ColdValue value, boolean mutatedExternalHeap) {
		ShimResult(@Nullable ColdValue value) {
			this(value, false);
		}
	}

	@Nonnull
	static Optional<ShimResult> tryInvoke(
			@Nonnull String owner,
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			int heapWaterMark,
			@Nonnull InstructionSite site,
			@Nonnull Provenance callProv
	) {
		return switch (owner) {
			case "java/lang/Object" -> handleObject(name, desc, receiver, callProv);
			case "java/lang/String" -> handleString(name, desc, receiver, args, heap, heapWaterMark, callProv);
			case "java/lang/StringBuilder" -> handleStringBuilder(name, desc, receiver, args, heap, heapWaterMark, callProv);
			case "java/lang/Math" -> handleMath(name, desc, args, callProv);
			case "java/lang/Integer" -> handleInteger(name, desc, receiver, args, heap, callProv);
			case "java/lang/Long" -> handleLong(name, desc, receiver, args, heap, callProv);
			case "java/lang/Character" -> handleCharacter(name, desc, receiver, args, heap, callProv);
			case "java/lang/System" -> handleSystem(name, desc, args, heap, heapWaterMark);
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleObject(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull Provenance callProv
	) {
		if ("<init>".equals(name) && "()V".equals(desc)) {
			return Optional.of(new ShimResult(null));
		}
		if ("equals".equals(name) && "(Ljava/lang/Object;)Z".equals(desc) && receiver != null) {
			return Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
		}
		return Optional.empty();
	}

	@Nonnull
	private static Optional<ShimResult> handleString(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			int heapWaterMark,
			@Nonnull Provenance callProv
	) {
		if ("<init>".equals(name) && receiver instanceof ColdValue.ObjectRef ref) {
			boolean external = ref.heapId() < heapWaterMark;
			if ("([C)V".equals(desc) && args.size() == 1 && args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				char[] chars = new char[arr.length()];
				for (int i = 0; i < arr.length(); i++) {
					if (arr.elements()[i] instanceof ColdValue.ConcreteInt ci) {
						chars[i] = (char) ci.value();
					} else {
						return Optional.of(new ShimResult(null, external));
					}
				}
				heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(chars)));
				return Optional.of(new ShimResult(null, external));
			}
			if ("([B)V".equals(desc) && args.size() == 1 && args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				byte[] bytes = new byte[arr.length()];
				for (int i = 0; i < arr.length(); i++) {
					if (arr.elements()[i] instanceof ColdValue.ConcreteInt ci) {
						bytes[i] = (byte) ci.value();
					} else {
						return Optional.of(new ShimResult(null, external));
					}
				}
				heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(bytes, StandardCharsets.UTF_8)));
				return Optional.of(new ShimResult(null, external));
			}
			if ("(Ljava/lang/String;)V".equals(desc) && args.size() == 1) {
				String s = resolveString(args.get(0), heap);
				if (s != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), s));
				}
				return Optional.of(new ShimResult(null, external));
			}
		}

		if ("valueOf".equals(name)) {
			if (args.size() == 1) {
				String rendered = renderAsString(args.get(0), desc, heap);
				if (rendered != null) {
					HeapObject.HeapString str = heap.newString(rendered);
					return Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				return Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
		}

		if (receiver == null) {
			return Optional.empty();
		}
		String str = resolveString(receiver, heap);
		if (str == null) {
			Type retType = Type.getReturnType(desc);
			if (retType.getSort() == Type.VOID) {
				return Optional.of(new ShimResult(null));
			}
			return Optional.of(new ShimResult(new ColdValue.UnknownValue(
					ValueKind.fromAsmType(retType),
					retType.getSort() == Type.OBJECT ? retType.getInternalName() : null,
					callProv
			)));
		}

		return switch (name + desc) {
			case "length()I" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.length(), callProv)));
			case "isEmpty()Z" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.isEmpty() ? 1 : 0, callProv)));
			case "hashCode()I" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.hashCode(), callProv)));
			case "charAt(I)C" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt idx && idx.value() >= 0 && idx.value() < str.length()) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.charAt(idx.value()), callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "substring(I)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt begin && begin.value() >= 0 && begin.value() <= str.length()) {
					HeapObject.HeapString sub = heap.newString(str.substring(begin.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(sub.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "substring(II)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt begin && args.get(1) instanceof ColdValue.ConcreteInt end
						&& begin.value() >= 0 && end.value() <= str.length() && begin.value() <= end.value()) {
					HeapObject.HeapString sub = heap.newString(str.substring(begin.value(), end.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(sub.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "concat(Ljava/lang/String;)Ljava/lang/String;" -> {
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					HeapObject.HeapString res = heap.newString(str.concat(other));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "equals(Ljava/lang/Object;)Z" -> {
				if (args.get(0) instanceof ColdValue.NullRef) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(0, callProv)));
				}
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.equals(other) ? 1 : 0, callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "toCharArray()[C" -> {
				char[] chars = str.toCharArray();
				HeapObject.HeapArray arr = heap.newArray("C", chars.length);
				for (int i = 0; i < chars.length; i++) {
					arr.elements()[i] = new ColdValue.ConcreteInt(chars[i], callProv);
				}
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(arr.id(), "[C", callProv)));
			}
			case "getBytes()[B" -> {
				byte[] bytes = str.getBytes(StandardCharsets.UTF_8);
				HeapObject.HeapArray arr = heap.newArray("B", bytes.length);
				for (int i = 0; i < bytes.length; i++) {
					arr.elements()[i] = new ColdValue.ConcreteInt(bytes[i], callProv);
				}
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(arr.id(), "[B", callProv)));
			}
			case "indexOf(I)I" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt ch) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.indexOf(ch.value()), callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "indexOf(Ljava/lang/String;)I" -> {
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.indexOf(other), callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "startsWith(Ljava/lang/String;)Z" -> {
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.startsWith(other) ? 1 : 0, callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "endsWith(Ljava/lang/String;)Z" -> {
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.endsWith(other) ? 1 : 0, callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "replace(CC)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt oldC && args.get(1) instanceof ColdValue.ConcreteInt newC) {
					HeapObject.HeapString res = heap.newString(str.replace((char) oldC.value(), (char) newC.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleStringBuilder(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			int heapWaterMark,
			@Nonnull Provenance callProv
	) {
		if (!(receiver instanceof ColdValue.ObjectRef ref)) {
			return Optional.empty();
		}
		boolean external = ref.heapId() < heapWaterMark;
		if ("<init>".equals(name)) {
			if ("()V".equals(desc) || "(I)V".equals(desc)) {
				heap.replaceObject(ref.heapId(), new HeapObject.HeapStringBuilder(ref.heapId(), ""));
				return Optional.of(new ShimResult(null, external));
			}
			if ("(Ljava/lang/String;)V".equals(desc) && args.size() == 1) {
				String initial = resolveString(args.get(0), heap);
				HeapObject.HeapStringBuilder sb = new HeapObject.HeapStringBuilder(ref.heapId(), initial != null ? initial : "");
				if (initial == null) {
					sb.markUnknown();
				}
				heap.replaceObject(ref.heapId(), sb);
				return Optional.of(new ShimResult(null, external));
			}
		}

		if (!(heap.getObject(ref.heapId()) instanceof HeapObject.HeapStringBuilder sb)) {
			return Optional.empty();
		}

		if ("append".equals(name) && args.size() == 1) {
			String rendered = renderAsString(args.get(0), desc, heap);
			if (rendered != null) {
				sb.buffer().append(rendered);
			} else {
				sb.markUnknown();
			}
			return Optional.of(new ShimResult(new ColdValue.ObjectRef(ref.heapId(), "java/lang/StringBuilder", callProv), external));
		}

		return switch (name + desc) {
			case "toString()Ljava/lang/String;" -> {
				if (sb.isUnknown()) {
					yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
				}
				HeapObject.HeapString str = heap.newString(sb.buffer().toString());
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
			}
			case "length()I" -> {
				if (sb.isUnknown()) {
					yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(sb.buffer().length(), callProv)));
			}
			case "reverse()Ljava/lang/StringBuilder;" -> {
				if (!sb.isUnknown()) {
					sb.buffer().reverse();
				}
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(ref.heapId(), "java/lang/StringBuilder", callProv), external));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleMath(
			@Nonnull String name,
			@Nonnull String desc,
			@Nonnull List<ColdValue> args,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "abs(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Math.abs(i.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "abs(J)J" -> args.get(0) instanceof ColdValue.ConcreteLong l
					? Optional.of(new ShimResult(new ColdValue.ConcreteLong(Math.abs(l.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			case "abs(F)F" -> args.get(0) instanceof ColdValue.ConcreteFloat f
					? Optional.of(new ShimResult(new ColdValue.ConcreteFloat(Math.abs(f.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.FLOAT, null, callProv)));
			case "abs(D)D" -> args.get(0) instanceof ColdValue.ConcreteDouble d
					? Optional.of(new ShimResult(new ColdValue.ConcreteDouble(Math.abs(d.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.DOUBLE, null, callProv)));
			case "min(II)I" -> (args.get(0) instanceof ColdValue.ConcreteInt a && args.get(1) instanceof ColdValue.ConcreteInt b)
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Math.min(a.value(), b.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "max(II)I" -> (args.get(0) instanceof ColdValue.ConcreteInt a && args.get(1) instanceof ColdValue.ConcreteInt b)
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Math.max(a.value(), b.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "min(JJ)J" -> (args.get(0) instanceof ColdValue.ConcreteLong a && args.get(1) instanceof ColdValue.ConcreteLong b)
					? Optional.of(new ShimResult(new ColdValue.ConcreteLong(Math.min(a.value(), b.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			case "max(JJ)J" -> (args.get(0) instanceof ColdValue.ConcreteLong a && args.get(1) instanceof ColdValue.ConcreteLong b)
					? Optional.of(new ShimResult(new ColdValue.ConcreteLong(Math.max(a.value(), b.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleInteger(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(I)Ljava/lang/Integer;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Integer");
				box.putField("value", "I", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Integer", callProv)));
			}
			case "intValue()I" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "I").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "parseInt(Ljava/lang/String;)I" -> {
				String s = resolveString(args.get(0), heap);
				if (s != null) {
					try {
						yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.parseInt(s), callProv)));
					} catch (NumberFormatException ignored) {
					}
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "toHexString(I)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt i) {
					HeapObject.HeapString str = heap.newString(Integer.toHexString(i.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "reverseBytes(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.reverseBytes(i.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "rotateLeft(II)I" -> (args.get(0) instanceof ColdValue.ConcreteInt i && args.get(1) instanceof ColdValue.ConcreteInt d)
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.rotateLeft(i.value(), d.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "rotateRight(II)I" -> (args.get(0) instanceof ColdValue.ConcreteInt i && args.get(1) instanceof ColdValue.ConcreteInt d)
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.rotateRight(i.value(), d.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "bitCount(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.bitCount(i.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleLong(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(J)Ljava/lang/Long;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Long");
				box.putField("value", "J", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Long", callProv)));
			}
			case "longValue()J" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "J").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			}
			case "reverseBytes(J)J" -> args.get(0) instanceof ColdValue.ConcreteLong l
					? Optional.of(new ShimResult(new ColdValue.ConcreteLong(Long.reverseBytes(l.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			case "rotateLeft(JI)J" -> (args.get(0) instanceof ColdValue.ConcreteLong l && args.get(1) instanceof ColdValue.ConcreteInt d)
					? Optional.of(new ShimResult(new ColdValue.ConcreteLong(Long.rotateLeft(l.value(), d.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			case "rotateRight(JI)J" -> (args.get(0) instanceof ColdValue.ConcreteLong l && args.get(1) instanceof ColdValue.ConcreteInt d)
					? Optional.of(new ShimResult(new ColdValue.ConcreteLong(Long.rotateRight(l.value(), d.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			case "bitCount(J)I" -> args.get(0) instanceof ColdValue.ConcreteLong l
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Long.bitCount(l.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleCharacter(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(C)Ljava/lang/Character;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Character");
				box.putField("value", "C", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Character", callProv)));
			}
			case "charValue()C" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "C").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleSystem(
			@Nonnull String name,
			@Nonnull String desc,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			int heapWaterMark
	) {
		if ("arraycopy".equals(name) && "(Ljava/lang/Object;ILjava/lang/Object;II)V".equals(desc)) {
			boolean mutatedExternal = false;
			if (args.get(0) instanceof ColdValue.ObjectRef srcRef
					&& args.get(1) instanceof ColdValue.ConcreteInt srcPos
					&& args.get(2) instanceof ColdValue.ObjectRef dstRef
					&& args.get(3) instanceof ColdValue.ConcreteInt dstPos
					&& args.get(4) instanceof ColdValue.ConcreteInt length
					&& heap.getObject(srcRef.heapId()) instanceof HeapObject.HeapArray srcArr
					&& heap.getObject(dstRef.heapId()) instanceof HeapObject.HeapArray dstArr) {
				mutatedExternal = dstRef.heapId() < heapWaterMark;
				int s = srcPos.value();
				int d = dstPos.value();
				int len = length.value();
				if (s >= 0 && d >= 0 && len >= 0
						&& s + len <= srcArr.length()
						&& d + len <= dstArr.length()) {
					System.arraycopy(srcArr.elements(), s, dstArr.elements(), d, len);
				}
			}
			return Optional.of(new ShimResult(null, mutatedExternal));
		}
		return Optional.empty();
	}

	@Nullable
	static String resolveString(@Nonnull ColdValue value, @Nonnull ColdHeap heap) {
		if (value instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapString hs) {
			return hs.value();
		}
		return null;
	}

	@Nullable
	private static String renderAsString(@Nonnull ColdValue value, @Nonnull String methodDesc, @Nonnull ColdHeap heap) {
		Type[] argTypes = Type.getArgumentTypes(methodDesc);
		if (argTypes.length != 1) {
			return null;
		}
		Type argType = argTypes[0];
		return switch (argType.getSort()) {
			case Type.BOOLEAN -> value instanceof ColdValue.ConcreteInt i ? Boolean.toString(i.value() != 0) : null;
			case Type.CHAR -> value instanceof ColdValue.ConcreteInt i ? Character.toString((char) i.value()) : null;
			case Type.BYTE, Type.SHORT, Type.INT -> value instanceof ColdValue.ConcreteInt i ? Integer.toString(i.value()) : null;
			case Type.LONG -> value instanceof ColdValue.ConcreteLong l ? Long.toString(l.value()) : null;
			case Type.FLOAT -> value instanceof ColdValue.ConcreteFloat f ? Float.toString(f.value()) : null;
			case Type.DOUBLE -> value instanceof ColdValue.ConcreteDouble d ? Double.toString(d.value()) : null;
			case Type.OBJECT -> {
				if (value instanceof ColdValue.NullRef) {
					yield "null";
				}
				yield resolveString(value, heap);
			}
			default -> null;
		};
	}
}
