package software.coley.coldspot.heap;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Sandboxed virtual heap for ColdSpot execution.
 */
public final class ColdHeap {
	private static final StaticConstants NO_CONSTANTS = new StaticConstants(Map.of(), Map.of());
	private final StaticConstants constants;
	private final Map<Integer, HeapObject> objects;
	private final Map<FieldKey, ColdValue> staticFields;
	private final Set<String> initializedClasses;
	private final Set<String> erroneousClasses = new HashSet<>();
	private final Map<String, Integer> interned = new HashMap<>();
	private final Map<Type, Integer> classTokens = new HashMap<>();
	private final Map<Type, Integer> methodTypes = new HashMap<>();
	private final Map<BoxKey, Integer> boxes = new HashMap<>();
	private int nextId;
	private AllocationBudget budget = new AllocationBudget();
	private int storage;

	// Charge arrays, growing strings and branch copies against a shared per-execution limit.
	// This also bounds products of dimensions in MULTIANEWARRAY.
	public static final int MAX_ELEMENTS = 1_000_000;
	private static final class AllocationBudget {
		long remaining = 4_000_000;
	}

	public static final class AllocationLimit extends RuntimeException {
		private AllocationLimit() {
			super(null, null, false, false);
		}
	}

	public void charge(int units) {
		if (units < 0 || (budget.remaining -= units) < 0) throw new AllocationLimit();
		storage += units;
	}

	public ColdHeap() {
		this(NO_CONSTANTS, new HashMap<>(), new HashMap<>(), new HashSet<>(), 1);
	}

	private ColdHeap(
			@Nonnull StaticConstants constants,
			@Nonnull Map<Integer, HeapObject> objects,
			@Nonnull Map<FieldKey, ColdValue> staticFields,
			@Nonnull Set<String> initializedClasses,
			int nextId
	) {
		this.constants = constants;
		this.objects = objects;
		this.staticFields = staticFields;
		this.initializedClasses = initializedClasses;
		this.nextId = nextId;
	}

	/**
	 * Creates a heap seeded with static constants whose storage can be shared by copies of the heap.
	 * Writes to fields and replacements of seeded strings are local to each heap.
	 *
	 * @param values
	 * 		Initial numeric and string constants indexed by field.
	 * @return Heap with the supplied static constants.
	 */
	@Nonnull
	public static ColdHeap withStaticConstants(@Nonnull Map<FieldKey, Object> values) {
		if (values.isEmpty()) {
			return new ColdHeap();
		}
		Map<FieldKey, ColdValue> fields = new HashMap<>();
		Map<Integer, HeapObject> strings = new HashMap<>();
		int nextId = 1;
		for (Map.Entry<FieldKey, Object> entry : values.entrySet()) {
			ColdValue value = switch (entry.getValue()) {
				case Integer i -> new ColdValue.ConcreteInt(i, Provenance.EMPTY);
				case Long l -> new ColdValue.ConcreteLong(l, Provenance.EMPTY);
				case Float f -> new ColdValue.ConcreteFloat(f, Provenance.EMPTY);
				case Double d -> new ColdValue.ConcreteDouble(d, Provenance.EMPTY);
				case String s -> {
					int id = nextId++;
					strings.put(id, new HeapObject.HeapString(id, s));
					yield new ColdValue.ObjectRef(id, "java/lang/String", Provenance.EMPTY);
				}
				default -> null;
			};
			if (value != null) {
				fields.put(Objects.requireNonNull(entry.getKey()), value);
			}
		}
		return new ColdHeap(new StaticConstants(fields, strings), new HashMap<>(), new HashMap<>(), new HashSet<>(), nextId);
	}

	/**
	 * Allocates a new {@link HeapObject.HeapInstance}.
	 */
	@Nonnull
	public HeapObject.HeapInstance newInstance(@Nonnull String internalType) {
		charge(16);
		int id = nextId++;
		HeapObject.HeapInstance instance = new HeapObject.HeapInstance(id, internalType);
		objects.put(id, instance);
		return instance;
	}

	/**
	 * Allocates a new {@link HeapObject.HeapArray}.
	 */
	@Nonnull
	public HeapObject.HeapArray newArray(@Nonnull String elementType, int length) {
		if (length < 0 || length > MAX_ELEMENTS) throw new AllocationLimit();
		charge(16 + length);
		int id = nextId++;
		HeapObject.HeapArray array = new HeapObject.HeapArray(id, elementType, length);
		objects.put(id, array);
		return array;
	}

	/**
	 * Allocates a new {@link HeapObject.HeapString}.
	 */
	@Nonnull
	public HeapObject.HeapString newString(@Nonnull String value) {
		charge(8 + value.length());
		int id = nextId++;
		HeapObject.HeapString str = new HeapObject.HeapString(id, value);
		objects.put(id, str);
		return str;
	}

	/**
	 * Allocates a new {@link HeapObject.HeapStringBuilder}.
	 */
	@Nonnull
	public HeapObject.HeapStringBuilder newStringBuilder(@Nonnull String initial) {
		charge(16 + initial.length());
		int id = nextId++;
		HeapObject.HeapStringBuilder sb = new HeapObject.HeapStringBuilder(id, initial);
		objects.put(id, sb);
		return sb;
	}

	/** LDC and String.intern share a per-heap pool, independent of the host's intern table. */
	@Nonnull
	public HeapObject.HeapString internString(@Nonnull String value) {
		Integer id = interned.get(value);
		if (id != null) return (HeapObject.HeapString) getObject(id);
		HeapObject.HeapString result = newString(value);
		interned.put(value, result.id());
		return result;
	}

	/** Reuse the guaranteed valueOf cache range, without retaining the provenance of the first lookup. */
	@Nonnull
	public ColdValue.ObjectRef box(@Nonnull String owner, @Nonnull String desc, @Nonnull ColdValue value, @Nonnull Provenance p) {
		ColdValue normalized = ColdValue.narrow(value, desc);
		long key = switch (normalized) {
			case ColdValue.ConcreteInt i -> i.value();
			case ColdValue.ConcreteLong l -> l.value();
			default -> Long.MAX_VALUE;
		};
		BoxKey cache = key >= -128 && key <= 127 ? new BoxKey(owner, (int) key) : null;
		Integer id = cache == null ? null : boxes.get(cache);
		if (id == null) {
			HeapObject.HeapInstance box = newInstance(owner);
			box.putField("value", desc, normalized.withProvenance(Provenance.EMPTY));
			id = box.id();
			if (cache != null) boxes.put(cache, id);
		}
		return new ColdValue.ObjectRef(id, owner, p);
	}

	private record BoxKey(String owner, int value) {}

	@Nonnull
	public HeapObject.HeapClass classToken(@Nonnull Type type) {
		int id = classTokens.computeIfAbsent(type, t -> {
			charge(8);
			int allocated = nextId++;
			objects.put(allocated, new HeapObject.HeapClass(allocated, t));
			return allocated;
		});
		return (HeapObject.HeapClass) objects.get(id);
	}

	@Nonnull
	public HeapObject.HeapHandle newHandle(@Nonnull Handle target) {
		charge(8);
		int id = nextId++;
		var handle = new HeapObject.HeapHandle(id, target);
		objects.put(id, handle);
		return handle;
	}

	@Nonnull
	public HeapObject.HeapMethodType methodType(@Nonnull Type type) {
		int id = methodTypes.computeIfAbsent(type, t -> {
			charge(8);
			int allocated = nextId++;
			objects.put(allocated, new HeapObject.HeapMethodType(allocated, t));
			return allocated;
		});
		return (HeapObject.HeapMethodType) objects.get(id);
	}

	@Nonnull
	public HeapObject.HeapLambda newLambda(@Nonnull String name, @Nonnull String descriptor,
	                                       @Nonnull Handle implementation, @Nonnull List<ColdValue> captures) {
		charge(16 + captures.size());
		int id = nextId++;
		HeapObject.HeapLambda lambda = new HeapObject.HeapLambda(id, name, descriptor, implementation, captures);
		objects.put(id, lambda);
		return lambda;
	}

	/**
	 * Replaces an existing heap object in place (used by constructors such as {@code String.<init>}).
	 */
	public void replaceObject(int heapId, @Nonnull HeapObject replacement) {
		if (replacement instanceof HeapObject.HeapString str) charge(str.value().length());
		objects.put(heapId, replacement);
	}

	@Nullable
	public HeapObject getObject(int heapId) {
		HeapObject object = objects.get(heapId);
		return object != null ? object : constants.strings().get(heapId);
	}

	@Nonnull
	public ColdValue getStaticField(@Nonnull FieldKey key) {
		ColdValue value = staticFields.get(key);
		if (value == null) {
			value = constants.fields().get(key);
		}
		return value != null ? value : defaultValueForDesc(key.desc());
	}

	public boolean hasStaticField(@Nonnull FieldKey key) {
		return staticFields.containsKey(key) || constants.fields.containsKey(key);
	}

	public boolean hasConstant(@Nonnull FieldKey key) {
		return constants.fields.containsKey(key);
	}

	/** Drop facts potentially invalidated by a call with unknown effects, including aliased arrays. */
	public void invalidateMutableState() {
		for (HeapObject object : objects.values()) {
			if (object instanceof HeapObject.HeapArray array) {
				Arrays.fill(array.elements(), ColdValue.unknown(Type.getType(array.elementType()), Provenance.EMPTY));
			} else if (object instanceof HeapObject.HeapInstance instance) {
				instance.invalidate();
			} else if (object instanceof HeapObject.HeapStringBuilder builder) {
				builder.markUnknown();
			}
		}
		boxes.clear();
		staticFields.replaceAll((key, value) -> constants.fields.containsKey(key) ? value :
				ColdValue.unknown(Type.getType(key.desc()), Provenance.EMPTY));
	}

	public void putStaticField(@Nonnull FieldKey key, @Nonnull ColdValue value) {
		staticFields.put(key, ColdValue.narrow(value, key.desc()));
	}

	public void markErroneous(@Nonnull String name) {
		erroneousClasses.add(name);
	}

	public boolean isErroneous(@Nonnull String name) {
		return erroneousClasses.contains(name);
	}

	public boolean isInitialized(@Nonnull String internalName) {
		return initializedClasses.contains(internalName);
	}

	public void markInitialized(@Nonnull String internalName) {
		initializedClasses.add(internalName);
	}

	/**
	 * @return Current next-allocation id watermark; objects with {@code id < watermark}
	 * were allocated before the current frame began.
	 */
	public int currentAllocationMark() {
		return nextId;
	}

	/**
	 * @return Deep copy of this heap for exploring forked branches.
	 */
	@Nonnull
	public ColdHeap copy() {
		Map<Integer, HeapObject> copiedObjects = new HashMap<>(objects.size() * 2);
		for (Map.Entry<Integer, HeapObject> entry : objects.entrySet()) {
			copiedObjects.put(entry.getKey(), entry.getValue().copy());
		}
		ColdHeap copy = new ColdHeap(
				constants,
				copiedObjects,
				new HashMap<>(staticFields),
				new HashSet<>(initializedClasses),
				nextId
		);
		copy.erroneousClasses.addAll(erroneousClasses);
		copy.interned.putAll(interned);
		copy.classTokens.putAll(classTokens);
		copy.methodTypes.putAll(methodTypes);
		copy.boxes.putAll(boxes);
		copy.storage = storage;
		return copy;
	}

	/** Like copy, but the allocation limit is shared across all paths in one execution. */
	@Nonnull
	public ColdHeap fork(int frameSlots) {
		if ((budget.remaining -= (long) storage + frameSlots + staticFields.size() + 16) < 0)
			throw new AllocationLimit();
		ColdHeap fork = copy();
		fork.budget = budget;
		return fork;
	}

	/** Join fields at normal returns. A heap id allocated after a fork may denote different objects. */
	public void joinStatics(@Nonnull ColdHeap other) {
		Set<FieldKey> keys = new HashSet<>(staticFields.keySet());
		keys.addAll(other.staticFields.keySet());
		for (FieldKey key : keys) {
			ColdValue left = getStaticField(key);
			ColdValue right = other.getStaticField(key);
			ColdValue joined = ColdValue.join(left, right);
			if (left instanceof ColdValue.ObjectRef a && right instanceof ColdValue.ObjectRef b) {
				if (getObject(a.heapId()) instanceof HeapObject.HeapString x &&
						other.getObject(b.heapId()) instanceof HeapObject.HeapString y && x.value().equals(y.value()))
					joined = left.withProvenance(joined.provenance());
				else
					joined = ColdValue.unknown(Type.getType(key.desc()), joined.provenance());
			}
			staticFields.put(key, joined);
		}
	}

	/**
	 * Returns the JVM default zero/null value for a field or array element descriptor.
	 */
	@Nonnull
	public static ColdValue defaultValueForDesc(@Nonnull String desc) {
		return switch (desc) {
			case "Z", "B", "C", "S", "I" -> new ColdValue.ConcreteInt(0, Provenance.EMPTY);
			case "J" -> new ColdValue.ConcreteLong(0L, Provenance.EMPTY);
			case "F" -> new ColdValue.ConcreteFloat(0.0f, Provenance.EMPTY);
			case "D" -> new ColdValue.ConcreteDouble(0.0d, Provenance.EMPTY);
			default -> new ColdValue.NullRef(Provenance.EMPTY);
		};
	}

	private record StaticConstants(Map<FieldKey, ColdValue> fields, Map<Integer, HeapObject> strings) {}
}
