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

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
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
			case "java/lang/StringBuilder" -> handleStringBuilder(name, desc, receiver, args, heap, heapWaterMark, callProv, "java/lang/StringBuilder");
			case "java/lang/StringBuffer" -> handleStringBuilder(name, desc, receiver, args, heap, heapWaterMark, callProv, "java/lang/StringBuffer");
			case "java/lang/Math" -> handleMath(name, desc, args, callProv);
			case "java/lang/Integer" -> handleInteger(name, desc, receiver, args, heap, callProv);
			case "java/lang/Long" -> handleLong(name, desc, receiver, args, heap, callProv);
			case "java/lang/Character" -> handleCharacter(name, desc, receiver, args, heap, callProv);
			case "java/lang/Byte" -> handleByte(name, desc, receiver, args, heap, callProv);
			case "java/lang/Short" -> handleShort(name, desc, receiver, args, heap, callProv);
			case "java/lang/Boolean" -> handleBoolean(name, desc, receiver, args, heap, callProv);
			case "java/lang/Float" -> handleFloat(name, desc, receiver, args, heap, callProv);
			case "java/lang/Double" -> handleDouble(name, desc, receiver, args, heap, callProv);
			case "java/nio/charset/Charset" -> handleCharset(name, desc, args, heap, callProv);
			case "java/util/Base64" -> handleBase64(name, desc, heap, callProv);
			case "java/util/Base64$Decoder" -> handleBase64Decoder(name, desc, receiver, args, heap, callProv);
			case "java/util/Arrays" -> handleArrays(name, desc, args, heap, heapWaterMark, callProv);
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
				char[] chars = extractCharArray(arr, 0, arr.length());
				if (chars != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(chars)));
				}
				return Optional.of(new ShimResult(null, external));
			}
			if ("([CII)V".equals(desc) && args.size() == 3
					&& args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& args.get(1) instanceof ColdValue.ConcreteInt off
					&& args.get(2) instanceof ColdValue.ConcreteInt count
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				char[] chars = extractCharArray(arr, off.value(), count.value());
				if (chars != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(chars)));
				}
				return Optional.of(new ShimResult(null, external));
			}
			if ("([B)V".equals(desc) && args.size() == 1 && args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				byte[] bytes = extractByteArray(arr, 0, arr.length());
				if (bytes != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(bytes, StandardCharsets.UTF_8)));
				}
				return Optional.of(new ShimResult(null, external));
			}
			if ("([BII)V".equals(desc) && args.size() == 3
					&& args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& args.get(1) instanceof ColdValue.ConcreteInt off
					&& args.get(2) instanceof ColdValue.ConcreteInt count
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				byte[] bytes = extractByteArray(arr, off.value(), count.value());
				if (bytes != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(bytes, StandardCharsets.UTF_8)));
				}
				return Optional.of(new ShimResult(null, external));
			}
			if (("([BLjava/lang/String;)V".equals(desc) || "([BLjava/nio/charset/Charset;)V".equals(desc))
					&& args.size() == 2
					&& args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				byte[] bytes = extractByteArray(arr, 0, arr.length());
				Charset cs = resolveCharset(args.get(1), heap);
				if (bytes != null && cs != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(bytes, cs)));
				}
				return Optional.of(new ShimResult(null, external));
			}
			if (("([BIILjava/lang/String;)V".equals(desc) || "([BIILjava/nio/charset/Charset;)V".equals(desc))
					&& args.size() == 4
					&& args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& args.get(1) instanceof ColdValue.ConcreteInt off
					&& args.get(2) instanceof ColdValue.ConcreteInt count
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				byte[] bytes = extractByteArray(arr, off.value(), count.value());
				Charset cs = resolveCharset(args.get(3), heap);
				if (bytes != null && cs != null) {
					heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), new String(bytes, cs)));
				}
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
				yield Optional.of(new ShimResult(newByteArrayRef(heap, bytes, callProv)));
			}
			case "getBytes(Ljava/lang/String;)[B", "getBytes(Ljava/nio/charset/Charset;)[B" -> {
				Charset cs = resolveCharset(args.get(0), heap);
				if (cs != null) {
					yield Optional.of(new ShimResult(newByteArrayRef(heap, str.getBytes(cs), callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "[B", callProv)));
			}
			case "toUpperCase()Ljava/lang/String;" -> {
				HeapObject.HeapString res = heap.newString(str.toUpperCase(Locale.ROOT));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
			}
			case "toLowerCase()Ljava/lang/String;" -> {
				HeapObject.HeapString res = heap.newString(str.toLowerCase(Locale.ROOT));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
			}
			case "trim()Ljava/lang/String;" -> {
				HeapObject.HeapString res = heap.newString(str.trim());
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
			}
			case "intern()Ljava/lang/String;" -> {
				HeapObject.HeapString res = heap.newString(str);
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
			}
			case "contains(Ljava/lang/CharSequence;)Z" -> {
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.contains(other) ? 1 : 0, callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "equalsIgnoreCase(Ljava/lang/String;)Z" -> {
				if (args.get(0) instanceof ColdValue.NullRef) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(0, callProv)));
				}
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.equalsIgnoreCase(other) ? 1 : 0, callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "repeat(I)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt count && count.value() >= 0 && count.value() <= 10_000) {
					HeapObject.HeapString res = heap.newString(str.repeat(count.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(res.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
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
			@Nonnull Provenance callProv,
			@Nonnull String internalType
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
			return Optional.of(new ShimResult(new ColdValue.ObjectRef(ref.heapId(), internalType, callProv), external));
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
			case "reverse()Ljava/lang/StringBuilder;", "reverse()Ljava/lang/StringBuffer;" -> {
				if (!sb.isUnknown()) {
					sb.buffer().reverse();
				}
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(ref.heapId(), internalType, callProv), external));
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
			case "parseInt(Ljava/lang/String;I)I" -> {
				String s = resolveString(args.get(0), heap);
				if (s != null && args.get(1) instanceof ColdValue.ConcreteInt radix) {
					try {
						yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.parseInt(s, radix.value()), callProv)));
					} catch (IllegalArgumentException ignored) {
					}
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "toString(I)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt i) {
					HeapObject.HeapString str = heap.newString(Integer.toString(i.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "toString(II)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt i && args.get(1) instanceof ColdValue.ConcreteInt radix) {
					HeapObject.HeapString str = heap.newString(Integer.toString(i.value(), radix.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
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
			case "numberOfLeadingZeros(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.numberOfLeadingZeros(i.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "numberOfTrailingZeros(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.numberOfTrailingZeros(i.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "highestOneBit(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.highestOneBit(i.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "lowestOneBit(I)I" -> args.get(0) instanceof ColdValue.ConcreteInt i
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.lowestOneBit(i.value()), callProv)))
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
			case "parseLong(Ljava/lang/String;)J" -> {
				String s = resolveString(args.get(0), heap);
				if (s != null) {
					try {
						yield Optional.of(new ShimResult(new ColdValue.ConcreteLong(Long.parseLong(s), callProv)));
					} catch (NumberFormatException ignored) {
					}
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			}
			case "parseLong(Ljava/lang/String;I)J" -> {
				String s = resolveString(args.get(0), heap);
				if (s != null && args.get(1) instanceof ColdValue.ConcreteInt radix) {
					try {
						yield Optional.of(new ShimResult(new ColdValue.ConcreteLong(Long.parseLong(s, radix.value()), callProv)));
					} catch (IllegalArgumentException ignored) {
					}
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			}
			case "toString(J)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteLong l) {
					HeapObject.HeapString str = heap.newString(Long.toString(l.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "toHexString(J)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteLong l) {
					HeapObject.HeapString str = heap.newString(Long.toHexString(l.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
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
			case "numberOfLeadingZeros(J)I" -> args.get(0) instanceof ColdValue.ConcreteLong l
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Long.numberOfLeadingZeros(l.value()), callProv)))
					: Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			case "numberOfTrailingZeros(J)I" -> args.get(0) instanceof ColdValue.ConcreteLong l
					? Optional.of(new ShimResult(new ColdValue.ConcreteInt(Long.numberOfTrailingZeros(l.value()), callProv)))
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
	private static Optional<ShimResult> handleByte(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(B)Ljava/lang/Byte;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Byte");
				box.putField("value", "B", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Byte", callProv)));
			}
			case "byteValue()B" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "B").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleShort(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(S)Ljava/lang/Short;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Short");
				box.putField("value", "S", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Short", callProv)));
			}
			case "shortValue()S" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "S").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleBoolean(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(Z)Ljava/lang/Boolean;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Boolean");
				box.putField("value", "Z", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Boolean", callProv)));
			}
			case "booleanValue()Z" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "Z").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleFloat(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(F)Ljava/lang/Float;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Float");
				box.putField("value", "F", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Float", callProv)));
			}
			case "floatValue()F" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "F").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.FLOAT, null, callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleDouble(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		return switch (name + desc) {
			case "valueOf(D)Ljava/lang/Double;" -> {
				HeapObject.HeapInstance box = heap.newInstance("java/lang/Double");
				box.putField("value", "D", args.get(0));
				yield Optional.of(new ShimResult(new ColdValue.ObjectRef(box.id(), "java/lang/Double", callProv)));
			}
			case "doubleValue()D" -> {
				if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance box) {
					yield Optional.of(new ShimResult(box.getField("value", "D").withProvenance(callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.DOUBLE, null, callProv)));
			}
			default -> Optional.empty();
		};
	}

	@Nonnull
	private static Optional<ShimResult> handleCharset(
			@Nonnull String name,
			@Nonnull String desc,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		if ("forName".equals(name) && "(Ljava/lang/String;)Ljava/nio/charset/Charset;".equals(desc) && args.size() == 1) {
			String csName = resolveString(args.get(0), heap);
			if (csName != null) {
				try {
					Charset cs = Charset.forName(csName);
					HeapObject.HeapInstance inst = heap.newInstance("java/nio/charset/Charset");
					HeapObject.HeapString canonical = heap.newString(cs.name());
					inst.putField("name", "Ljava/lang/String;", new ColdValue.ObjectRef(canonical.id(), "java/lang/String", callProv));
					return Optional.of(new ShimResult(new ColdValue.ObjectRef(inst.id(), "java/nio/charset/Charset", callProv)));
				} catch (IllegalArgumentException ignored) {
				}
			}
			return Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/nio/charset/Charset", callProv)));
		}
		return Optional.empty();
	}

	@Nonnull
	private static Optional<ShimResult> handleBase64(
			@Nonnull String name,
			@Nonnull String desc,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		if (!"()Ljava/util/Base64$Decoder;".equals(desc)) {
			return Optional.empty();
		}
		int mode = switch (name) {
			case "getDecoder" -> 0;
			case "getUrlDecoder" -> 1;
			case "getMimeDecoder" -> 2;
			default -> -1;
		};
		if (mode < 0) {
			return Optional.empty();
		}
		HeapObject.HeapInstance decoder = heap.newInstance("java/util/Base64$Decoder");
		decoder.putField("mode", "I", new ColdValue.ConcreteInt(mode, callProv));
		return Optional.of(new ShimResult(new ColdValue.ObjectRef(decoder.id(), "java/util/Base64$Decoder", callProv)));
	}

	@Nonnull
	private static Optional<ShimResult> handleBase64Decoder(
			@Nonnull String name,
			@Nonnull String desc,
			@Nullable ColdValue receiver,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			@Nonnull Provenance callProv
	) {
		if (!"decode".equals(name) || args.size() != 1) {
			return Optional.empty();
		}
		int mode = 0;
		if (receiver instanceof ColdValue.ObjectRef ref
				&& heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance inst
				&& inst.getField("mode", "I") instanceof ColdValue.ConcreteInt ci) {
			mode = ci.value();
		}
		Base64.Decoder decoder = switch (mode) {
			case 1 -> Base64.getUrlDecoder();
			case 2 -> Base64.getMimeDecoder();
			default -> Base64.getDecoder();
		};
		if ("(Ljava/lang/String;)[B".equals(desc)) {
			String s = resolveString(args.get(0), heap);
			if (s != null) {
				try {
					return Optional.of(new ShimResult(newByteArrayRef(heap, decoder.decode(s), callProv)));
				} catch (IllegalArgumentException ignored) {
				}
			}
			return Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "[B", callProv)));
		}
		if ("([B)[B".equals(desc)) {
			if (args.get(0) instanceof ColdValue.ObjectRef arrRef
					&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
				byte[] bytes = extractByteArray(arr, 0, arr.length());
				if (bytes != null) {
					try {
						return Optional.of(new ShimResult(newByteArrayRef(heap, decoder.decode(bytes), callProv)));
					} catch (IllegalArgumentException ignored) {
					}
				}
			}
			return Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "[B", callProv)));
		}
		return Optional.empty();
	}

	@Nonnull
	private static Optional<ShimResult> handleArrays(
			@Nonnull String name,
			@Nonnull String desc,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap heap,
			int heapWaterMark,
			@Nonnull Provenance callProv
	) {
		if ("copyOf".equals(name) && args.size() == 2 && args.get(1) instanceof ColdValue.ConcreteInt newLen
				&& newLen.value() >= 0 && newLen.value() <= 1_000_000
				&& args.get(0) instanceof ColdValue.ObjectRef arrRef
				&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
			if ("([BI)[B".equals(desc)) {
				byte[] src = extractByteArray(arr, 0, arr.length());
				if (src != null) {
					return Optional.of(new ShimResult(newByteArrayRef(heap, Arrays.copyOf(src, newLen.value()), callProv)));
				}
			} else if ("([CI)[C".equals(desc)) {
				char[] src = extractCharArray(arr, 0, arr.length());
				if (src != null) {
					return Optional.of(new ShimResult(newCharArrayRef(heap, Arrays.copyOf(src, newLen.value()), callProv)));
				}
			} else if ("([II)[I".equals(desc)) {
				int[] src = extractIntArray(arr, 0, arr.length());
				if (src != null) {
					return Optional.of(new ShimResult(newIntArrayRef(heap, Arrays.copyOf(src, newLen.value()), callProv)));
				}
			}
		}
		if ("copyOfRange".equals(name) && args.size() == 3
				&& args.get(1) instanceof ColdValue.ConcreteInt from
				&& args.get(2) instanceof ColdValue.ConcreteInt to
				&& from.value() >= 0 && to.value() >= from.value() && (to.value() - from.value()) <= 1_000_000
				&& args.get(0) instanceof ColdValue.ObjectRef arrRef
				&& heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr
				&& from.value() <= arr.length()) {
			if ("([BII)[B".equals(desc)) {
				byte[] src = extractByteArray(arr, 0, arr.length());
				if (src != null) {
					return Optional.of(new ShimResult(newByteArrayRef(heap, Arrays.copyOfRange(src, from.value(), to.value()), callProv)));
				}
			} else if ("([CII)[C".equals(desc)) {
				char[] src = extractCharArray(arr, 0, arr.length());
				if (src != null) {
					return Optional.of(new ShimResult(newCharArrayRef(heap, Arrays.copyOfRange(src, from.value(), to.value()), callProv)));
				}
			} else if ("([III)[I".equals(desc)) {
				int[] src = extractIntArray(arr, 0, arr.length());
				if (src != null) {
					return Optional.of(new ShimResult(newIntArrayRef(heap, Arrays.copyOfRange(src, from.value(), to.value()), callProv)));
				}
			}
		}
		if ("fill".equals(name) && args.size() == 2 && ("([BB)V".equals(desc) || "([CC)V".equals(desc) || "([II)V".equals(desc))) {
			boolean mutatedExternal = false;
			if (args.get(0) instanceof ColdValue.ObjectRef arrRef) {
				mutatedExternal = arrRef.heapId() < heapWaterMark;
				if (heap.getObject(arrRef.heapId()) instanceof HeapObject.HeapArray arr) {
					ColdValue fillVal = args.get(1);
					for (int i = 0; i < arr.length(); i++) {
						arr.elements()[i] = fillVal;
					}
				}
			} else {
				mutatedExternal = true;
			}
			return Optional.of(new ShimResult(null, mutatedExternal));
		}
		return Optional.empty();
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
	private static Charset resolveCharset(@Nonnull ColdValue value, @Nonnull ColdHeap heap) {
		String name = resolveString(value, heap);
		if (name == null && value instanceof ColdValue.ObjectRef ref
				&& heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance inst
				&& "java/nio/charset/Charset".equals(inst.internalType())) {
			name = resolveString(inst.getField("name", "Ljava/lang/String;"), heap);
		}
		if (name == null) {
			return null;
		}
		try {
			return Charset.forName(name);
		} catch (IllegalArgumentException ignored) {
			return null;
		}
	}

	@Nullable
	private static char[] extractCharArray(@Nonnull HeapObject.HeapArray arr, int offset, int count) {
		if (offset < 0 || count < 0 || offset + count > arr.length()) {
			return null;
		}
		char[] chars = new char[count];
		for (int i = 0; i < count; i++) {
			if (arr.elements()[offset + i] instanceof ColdValue.ConcreteInt ci) {
				chars[i] = (char) ci.value();
			} else {
				return null;
			}
		}
		return chars;
	}

	@Nullable
	private static byte[] extractByteArray(@Nonnull HeapObject.HeapArray arr, int offset, int count) {
		if (offset < 0 || count < 0 || offset + count > arr.length()) {
			return null;
		}
		byte[] bytes = new byte[count];
		for (int i = 0; i < count; i++) {
			if (arr.elements()[offset + i] instanceof ColdValue.ConcreteInt ci) {
				bytes[i] = (byte) ci.value();
			} else {
				return null;
			}
		}
		return bytes;
	}

	@Nullable
	private static int[] extractIntArray(@Nonnull HeapObject.HeapArray arr, int offset, int count) {
		if (offset < 0 || count < 0 || offset + count > arr.length()) {
			return null;
		}
		int[] ints = new int[count];
		for (int i = 0; i < count; i++) {
			if (arr.elements()[offset + i] instanceof ColdValue.ConcreteInt ci) {
				ints[i] = ci.value();
			} else {
				return null;
			}
		}
		return ints;
	}

	@Nonnull
	private static ColdValue.ObjectRef newByteArrayRef(@Nonnull ColdHeap heap, @Nonnull byte[] bytes, @Nonnull Provenance prov) {
		HeapObject.HeapArray arr = heap.newArray("B", bytes.length);
		for (int i = 0; i < bytes.length; i++) {
			arr.elements()[i] = new ColdValue.ConcreteInt(bytes[i], prov);
		}
		return new ColdValue.ObjectRef(arr.id(), "[B", prov);
	}

	@Nonnull
	private static ColdValue.ObjectRef newCharArrayRef(@Nonnull ColdHeap heap, @Nonnull char[] chars, @Nonnull Provenance prov) {
		HeapObject.HeapArray arr = heap.newArray("C", chars.length);
		for (int i = 0; i < chars.length; i++) {
			arr.elements()[i] = new ColdValue.ConcreteInt(chars[i], prov);
		}
		return new ColdValue.ObjectRef(arr.id(), "[C", prov);
	}

	@Nonnull
	private static ColdValue.ObjectRef newIntArrayRef(@Nonnull ColdHeap heap, @Nonnull int[] ints, @Nonnull Provenance prov) {
		HeapObject.HeapArray arr = heap.newArray("I", ints.length);
		for (int i = 0; i < ints.length; i++) {
			arr.elements()[i] = new ColdValue.ConcreteInt(ints[i], prov);
		}
		return new ColdValue.ObjectRef(arr.id(), "[I", prov);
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
