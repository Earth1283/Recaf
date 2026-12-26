package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Type;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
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
	record ShimResult(@Nullable ColdValue value, boolean mutatedExternalHeap, @Nullable String exceptionType) {
		ShimResult(@Nullable ColdValue value, boolean mutatedExternalHeap) {
			this(value, mutatedExternalHeap, null);
		}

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
			@Nonnull ClassHierarchy hierarchy,
			@Nonnull Provenance callProv
	) {
		if (name.equals("<init>") && (desc.equals("()V") || desc.equals("(Ljava/lang/String;)V")) &&
				receiver instanceof ColdValue.ObjectRef ref && switch (owner) {
			case "java/lang/Throwable", "java/lang/Error", "java/lang/Exception", "java/lang/RuntimeException",
					"java/lang/IllegalArgumentException", "java/lang/IllegalStateException", "java/lang/NullPointerException",
					"java/lang/ArithmeticException", "java/lang/UnsupportedOperationException", "java/lang/ClassCastException",
					"java/lang/IndexOutOfBoundsException", "java/lang/ArrayIndexOutOfBoundsException",
					"java/lang/StringIndexOutOfBoundsException", "java/lang/NumberFormatException" -> true;
			default -> false;
		}) {
			if (!ref.internalType().equals(owner)) return Optional.empty();
			if (heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance instance && !args.isEmpty())
				instance.putField("detailMessage", "Ljava/lang/String;", args.getFirst());
			return Optional.of(new ShimResult(null, ref.heapId() < heapWaterMark));
		}
		if ("getClass".equals(name) && "()Ljava/lang/Class;".equals(desc) && receiver instanceof ColdValue.ObjectRef ref
				&& !(heap.getObject(ref.heapId()) instanceof HeapObject.HeapLambda)
				&& !(heap.getObject(ref.heapId()) instanceof HeapObject.HeapHandle))
			return classValue(Type.getObjectType(ref.internalType()), heap, callProv);
		if (receiver instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapMethodType mt) {
			return switch (name + desc) {
				case "returnType()Ljava/lang/Class;" -> classValue(mt.type().getReturnType(), heap, callProv);
				case "parameterCount()I" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(mt.type().getArgumentTypes().length, callProv)));
				case "toMethodDescriptorString()Ljava/lang/String;" -> string(mt.type().getDescriptor(), heap, callProv);
				default -> Optional.empty();
			};
		}
		if (receiver instanceof ColdValue.ObjectRef ref && ref.internalType().equals("java/lang/String")
				&& (owner.equals("java/lang/Object") || owner.equals("java/lang/CharSequence"))) owner = "java/lang/String";
		return switch (owner) {
			case "java/lang/Object" -> "<init>".equals(name) && "()V".equals(desc)
					? Optional.of(new ShimResult(null)) : Optional.empty();
			case "java/lang/Class" -> handleClass(name, desc, receiver, args, heap, hierarchy, callProv);
			case "java/util/Objects" -> handleObjects(name, desc, args, callProv);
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
			case "java/lang/System" -> handleSystem(name, desc, args, heap, heapWaterMark, hierarchy);
			default -> Optional.empty();
		};
	}

	private static Optional<ShimResult> failure(String type) {
		return Optional.of(new ShimResult(null, false, type));
	}

	private static Optional<ShimResult> bool(boolean value, Provenance p) {
		return Optional.of(new ShimResult(new ColdValue.ConcreteInt(value ? 1 : 0, p)));
	}

	private static Optional<ShimResult> string(String value, ColdHeap heap, Provenance p) {
		return Optional.of(new ShimResult(new ColdValue.ObjectRef(heap.newString(value).id(), "java/lang/String", p)));
	}

	private static Optional<ShimResult> classValue(Type type, ColdHeap heap, Provenance p) {
		return Optional.of(new ShimResult(new ColdValue.ObjectRef(heap.classToken(type).id(), "java/lang/Class", p)));
	}

	private static Optional<ShimResult> handleClass(String name, String desc, @Nullable ColdValue receiver,
	                                                List<ColdValue> args, ColdHeap heap, ClassHierarchy hierarchy, Provenance p) {
		if (!(receiver instanceof ColdValue.ObjectRef ref) ||
				!(heap.getObject(ref.heapId()) instanceof HeapObject.HeapClass token)) return Optional.empty();
		Type type = token.type();
		return switch (name + desc) {
			case "getName()Ljava/lang/String;" -> string(type.getSort() == Type.ARRAY
					? type.getDescriptor().replace('/', '.') : type.getClassName(), heap, p);
			case "getTypeName()Ljava/lang/String;" -> string(type.getClassName(), heap, p);
			case "descriptorString()Ljava/lang/String;" -> string(type.getDescriptor(), heap, p);
			case "isPrimitive()Z" -> bool(type.getSort() < Type.ARRAY, p);
			case "isArray()Z" -> bool(type.getSort() == Type.ARRAY, p);
			case "getComponentType()Ljava/lang/Class;" -> type.getSort() == Type.ARRAY
					? classValue(Type.getType(type.getDescriptor().substring(1)), heap, p)
					: Optional.of(new ShimResult(new ColdValue.NullRef(p)));
			case "isAssignableFrom(Ljava/lang/Class;)Z", "isInstance(Ljava/lang/Object;)Z" -> {
				boolean instance = name.equals("isInstance");
				if (args.getFirst() instanceof ColdValue.NullRef)
					yield instance ? bool(false, p) : failure("java/lang/NullPointerException");
				if (!(args.getFirst() instanceof ColdValue.ObjectRef value)) yield Optional.empty();
				Type from;
				if (instance) from = Type.getObjectType(value.internalType());
				else if (heap.getObject(value.heapId()) instanceof HeapObject.HeapClass other) from = other.type();
				else yield Optional.empty();
				if (type.getSort() < Type.ARRAY || from.getSort() < Type.ARRAY) yield bool(type.equals(from), p);
				Boolean matches = hierarchy.isAssignable(from.getInternalName(), type.getInternalName());
				yield matches == null ? Optional.empty() : bool(matches, p);
			}
			default -> Optional.empty();
		};
	}

	private static Optional<ShimResult> handleObjects(String name, String desc, List<ColdValue> args, Provenance p) {
		if (args.isEmpty()) return Optional.empty();
		ColdValue first = args.getFirst();
		boolean isNull = first instanceof ColdValue.NullRef;
		if (!isNull && !ColdValue.isGuaranteedNonNull(first)) return Optional.empty();
		return switch (name + desc) {
			case "isNull(Ljava/lang/Object;)Z" -> bool(isNull, p);
			case "nonNull(Ljava/lang/Object;)Z" -> bool(!isNull, p);
			case "requireNonNull(Ljava/lang/Object;)Ljava/lang/Object;",
					"requireNonNull(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;" ->
					isNull ? failure("java/lang/NullPointerException") : Optional.of(new ShimResult(first.withProvenance(p)));
			default -> Optional.empty();
		};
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
			if (desc.equals("()V")) {
				heap.replaceObject(ref.heapId(), new HeapObject.HeapString(ref.heapId(), ""));
				return Optional.of(new ShimResult(null, external));
			}
			if (!args.isEmpty() && args.getFirst() instanceof ColdValue.NullRef) return failure("java/lang/NullPointerException");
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
				if (off.value() < 0 || count.value() < 0 || off.value() > arr.length() - count.value())
					return failure("java/lang/StringIndexOutOfBoundsException");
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
				if (off.value() < 0 || count.value() < 0 || off.value() > arr.length() - count.value())
					return failure("java/lang/StringIndexOutOfBoundsException");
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
				if (cs == null) return Optional.empty();
				if (bytes != null) {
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
				if (off.value() < 0 || count.value() < 0 || off.value() > arr.length() - count.value())
					return failure("java/lang/StringIndexOutOfBoundsException");
				byte[] bytes = extractByteArray(arr, off.value(), count.value());
				Charset cs = resolveCharset(args.get(3), heap);
				if (cs == null) return Optional.empty();
				if (bytes != null) {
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

		if (("copyValueOf".equals(name) || "valueOf".equals(name)) && desc.startsWith("([C")) {
			if (args.getFirst() instanceof ColdValue.NullRef) return failure("java/lang/NullPointerException");
			if (args.getFirst() instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray arr) {
				int start = 0, length = arr.length();
				if (args.size() == 3 && args.get(1) instanceof ColdValue.ConcreteInt off && args.get(2) instanceof ColdValue.ConcreteInt count) {
					start = off.value();
					length = count.value();
				} else if (args.size() != 1) return Optional.empty();
				if (start < 0 || length < 0 || start > arr.length() - length) return failure("java/lang/StringIndexOutOfBoundsException");
				char[] chars = extractCharArray(arr, start, length);
				if (chars != null) return string(new String(chars), heap, callProv);
			}
			return Optional.empty();
		}
		if ("valueOf".equals(name)) {
			if (args.size() == 1) {
				if (args.getFirst() instanceof ColdValue.ObjectRef ref && heap.getObject(ref.heapId()) instanceof HeapObject.HeapString)
					return Optional.of(new ShimResult(ref.withProvenance(callProv)));
				String rendered = renderAsString(args.get(0), Type.getArgumentTypes(desc)[0], heap);
				if (rendered != null) {
					HeapObject.HeapString str = heap.newString(rendered);
					return Optional.of(new ShimResult(new ColdValue.ObjectRef(str.id(), "java/lang/String", callProv)));
				}
				return Optional.empty();
			}
		}

		if (receiver == null) {
			return Optional.empty();
		}
		String str = resolveString(receiver, heap);
		if (str == null) return Optional.empty();

		return switch (name + desc) {
			case "toString()Ljava/lang/String;" -> Optional.of(new ShimResult(receiver.withProvenance(callProv)));
			case "length()I" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.length(), callProv)));
			case "isEmpty()Z" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.isEmpty() ? 1 : 0, callProv)));
			case "hashCode()I" -> Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.hashCode(), callProv)));
			case "charAt(I)C" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt idx) {
					if (idx.value() < 0 || idx.value() >= str.length()) yield failure("java/lang/StringIndexOutOfBoundsException");
					yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(str.charAt(idx.value()), callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "substring(I)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt begin) {
					if (begin.value() < 0 || begin.value() > str.length()) yield failure("java/lang/StringIndexOutOfBoundsException");
					if (begin.value() == 0) yield Optional.of(new ShimResult(receiver.withProvenance(callProv)));
					HeapObject.HeapString sub = heap.newString(str.substring(begin.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(sub.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "substring(II)Ljava/lang/String;" -> {
				if (args.get(0) instanceof ColdValue.ConcreteInt begin && args.get(1) instanceof ColdValue.ConcreteInt end) {
					if (begin.value() < 0 || end.value() > str.length() || begin.value() > end.value())
						yield failure("java/lang/StringIndexOutOfBoundsException");
					if (begin.value() == 0 && end.value() == str.length()) yield Optional.of(new ShimResult(receiver.withProvenance(callProv)));
					HeapObject.HeapString sub = heap.newString(str.substring(begin.value(), end.value()));
					yield Optional.of(new ShimResult(new ColdValue.ObjectRef(sub.id(), "java/lang/String", callProv)));
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/String", callProv)));
			}
			case "concat(Ljava/lang/String;)Ljava/lang/String;" -> {
				if (args.getFirst() instanceof ColdValue.NullRef) yield failure("java/lang/NullPointerException");
				String other = resolveString(args.get(0), heap);
				if (other != null) {
					if (other.isEmpty()) yield Optional.of(new ShimResult(receiver.withProvenance(callProv)));
					if ((long) str.length() + other.length() > ColdHeap.MAX_ELEMENTS) throw ExecutionLimit.INSTANCE;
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
				HeapObject.HeapString res = heap.internString(str);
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
				if (args.get(0) instanceof ColdValue.ConcreteInt count) {
					if (count.value() < 0) yield failure("java/lang/IllegalArgumentException");
					if ((long) str.length() * count.value() > ColdHeap.MAX_ELEMENTS) throw ExecutionLimit.INSTANCE;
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
			if ("(I)V".equals(desc)) {
				if (!(args.getFirst() instanceof ColdValue.ConcreteInt capacity)) return Optional.empty();
				if (capacity.value() < 0) return failure("java/lang/NegativeArraySizeException");
			}
			if ("()V".equals(desc) || "(I)V".equals(desc)) {
				heap.replaceObject(ref.heapId(), new HeapObject.HeapStringBuilder(ref.heapId(), ""));
				return Optional.of(new ShimResult(null, external));
			}
			if ("(Ljava/lang/String;)V".equals(desc) && args.size() == 1) {
				if (args.get(0) instanceof ColdValue.NullRef) return failure("java/lang/NullPointerException");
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
			if (desc.startsWith("([C") && args.getFirst() instanceof ColdValue.NullRef) return failure("java/lang/NullPointerException");
			String rendered = renderAsString(args.get(0), Type.getArgumentTypes(desc)[0], heap);
			if (rendered == null && (desc.startsWith("(Ljava/lang/Object;") || desc.startsWith("(Ljava/lang/CharSequence;")))
				return Optional.empty();
			if (rendered != null) {
				heap.charge(rendered.length());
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Integer", "I", args.getFirst(), callProv)));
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
					} catch (NumberFormatException invalid) {
						yield failure("java/lang/NumberFormatException");
					}
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.INT, null, callProv)));
			}
			case "parseInt(Ljava/lang/String;I)I" -> {
				String s = resolveString(args.get(0), heap);
				if (s != null && args.get(1) instanceof ColdValue.ConcreteInt radix) {
					try {
						yield Optional.of(new ShimResult(new ColdValue.ConcreteInt(Integer.parseInt(s, radix.value()), callProv)));
					} catch (NumberFormatException invalid) {
						yield failure("java/lang/NumberFormatException");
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Long", "J", args.getFirst(), callProv)));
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
					} catch (NumberFormatException invalid) {
						yield failure("java/lang/NumberFormatException");
					}
				}
				yield Optional.of(new ShimResult(new ColdValue.UnknownValue(ValueKind.LONG, null, callProv)));
			}
			case "parseLong(Ljava/lang/String;I)J" -> {
				String s = resolveString(args.get(0), heap);
				if (s != null && args.get(1) instanceof ColdValue.ConcreteInt radix) {
					try {
						yield Optional.of(new ShimResult(new ColdValue.ConcreteLong(Long.parseLong(s, radix.value()), callProv)));
					} catch (NumberFormatException invalid) {
						yield failure("java/lang/NumberFormatException");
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Character", "C", args.getFirst(), callProv)));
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Byte", "B", args.getFirst(), callProv)));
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Short", "S", args.getFirst(), callProv)));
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Boolean", "Z", args.getFirst(), callProv)));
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Float", "F", args.getFirst(), callProv)));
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
				yield Optional.of(new ShimResult(heap.box("java/lang/Double", "D", args.getFirst(), callProv)));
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
		int mode;
		if (receiver instanceof ColdValue.ObjectRef ref
				&& heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance inst
				&& inst.getField("mode", "I") instanceof ColdValue.ConcreteInt ci) {
			mode = ci.value();
		} else return Optional.empty();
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
				} catch (IllegalArgumentException invalid) {
					return failure("java/lang/IllegalArgumentException");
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
					} catch (IllegalArgumentException invalid) {
					return failure("java/lang/IllegalArgumentException");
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
			if (args.getFirst() instanceof ColdValue.NullRef) return failure("java/lang/NullPointerException");
			if (!(args.getFirst() instanceof ColdValue.ObjectRef ref)
					|| !(heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray array)) return Optional.empty();
			Arrays.fill(array.elements(), ColdValue.narrow(args.get(1), array.elementType()));
			return Optional.of(new ShimResult(null, ref.heapId() < heapWaterMark));
		}
		return Optional.empty();
	}

	private static Optional<ShimResult> handleSystem(String name, String desc, List<ColdValue> args, ColdHeap heap,
	                                                 int heapWaterMark, ClassHierarchy hierarchy) {
		if (!name.equals("arraycopy") || !desc.equals("(Ljava/lang/Object;ILjava/lang/Object;II)V")) return Optional.empty();
		if (args.get(0) instanceof ColdValue.NullRef || args.get(2) instanceof ColdValue.NullRef)
			return failure("java/lang/NullPointerException");
		if (!(args.get(0) instanceof ColdValue.ObjectRef src) || !(args.get(2) instanceof ColdValue.ObjectRef dst))
			return Optional.empty();
		if (!(heap.getObject(src.heapId()) instanceof HeapObject.HeapArray source) ||
				!(heap.getObject(dst.heapId()) instanceof HeapObject.HeapArray destination))
			return failure("java/lang/ArrayStoreException");
		Type from = Type.getType(source.elementType()), to = Type.getType(destination.elementType());
		if ((from.getSort() < Type.ARRAY || to.getSort() < Type.ARRAY) && !from.equals(to))
			return failure("java/lang/ArrayStoreException");
		if (!(args.get(1) instanceof ColdValue.ConcreteInt srcPos) || !(args.get(3) instanceof ColdValue.ConcreteInt dstPos)
				|| !(args.get(4) instanceof ColdValue.ConcreteInt length)) return Optional.empty();
		int start = srcPos.value(), offset = dstPos.value(), count = length.value();
		if (start < 0 || offset < 0 || count < 0 || start > source.length() - count || offset > destination.length() - count)
			return failure("java/lang/ArrayIndexOutOfBoundsException");
		boolean external = dst.heapId() < heapWaterMark;
		if (from.equals(to) || Boolean.TRUE.equals(hierarchy.isAssignable(from.getInternalName(), to.getInternalName()))) {
			System.arraycopy(source.elements(), start, destination.elements(), offset, count);
		} else {
			// On ArrayStoreException the JVM leaves the successfully copied prefix in place.
			for (int i = 0; i < count; i++) {
				ColdValue element = source.elements()[start + i];
				if (!(element instanceof ColdValue.NullRef)) {
					if (!(element instanceof ColdValue.ObjectRef ref)) return Optional.empty();
					Boolean ok = hierarchy.isAssignable(ref.internalType(), to.getInternalName());
					if (ok == null) return Optional.empty();
					if (!ok) return Optional.of(new ShimResult(null, external && i > 0, "java/lang/ArrayStoreException"));
				}
				destination.elements()[offset + i] = element;
			}
		}
		return Optional.of(new ShimResult(null, external));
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
		if (offset < 0 || count < 0 || offset > arr.length() - count) {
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
		if (offset < 0 || count < 0 || offset > arr.length() - count) {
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
		if (offset < 0 || count < 0 || offset > arr.length() - count) {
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
	static String renderAsString(@Nonnull ColdValue value, @Nonnull Type argType, @Nonnull ColdHeap heap) {
		return switch (argType.getSort()) {
			case Type.BOOLEAN -> value instanceof ColdValue.ConcreteInt i ? Boolean.toString(i.value() != 0) : null;
			case Type.CHAR -> value instanceof ColdValue.ConcreteInt i ? Character.toString((char) i.value()) : null;
			case Type.BYTE, Type.SHORT, Type.INT -> value instanceof ColdValue.ConcreteInt i ? Integer.toString(i.value()) : null;
			case Type.LONG -> value instanceof ColdValue.ConcreteLong l ? Long.toString(l.value()) : null;
			case Type.FLOAT -> value instanceof ColdValue.ConcreteFloat f ? Float.toString(f.value()) : null;
			case Type.DOUBLE -> value instanceof ColdValue.ConcreteDouble d ? Double.toString(d.value()) : null;
			case Type.ARRAY -> {
				if (argType.getDescriptor().equals("[C") && value instanceof ColdValue.ObjectRef ref
						&& heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray array) {
					char[] chars = extractCharArray(array, 0, array.length());
					if (chars != null) yield new String(chars);
				}
				yield null;
			}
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
