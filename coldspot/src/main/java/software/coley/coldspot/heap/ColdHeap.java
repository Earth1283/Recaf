package software.coley.coldspot.heap;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Sandboxed virtual heap for ColdSpot execution.
 */
public final class ColdHeap {
	private final Map<Integer, HeapObject> objects;
	private final Map<FieldKey, ColdValue> staticFields;
	private final Set<String> initializedClasses;
	private int nextId;

	public ColdHeap() {
		this.objects = new HashMap<>();
		this.staticFields = new HashMap<>();
		this.initializedClasses = new HashSet<>();
		this.nextId = 1;
	}

	private ColdHeap(
			@Nonnull Map<Integer, HeapObject> objects,
			@Nonnull Map<FieldKey, ColdValue> staticFields,
			@Nonnull Set<String> initializedClasses,
			int nextId
	) {
		this.objects = objects;
		this.staticFields = staticFields;
		this.initializedClasses = initializedClasses;
		this.nextId = nextId;
	}

	/**
	 * Allocates a new {@link HeapObject.HeapInstance}.
	 */
	@Nonnull
	public HeapObject.HeapInstance newInstance(@Nonnull String internalType) {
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
		int id = nextId++;
		HeapObject.HeapStringBuilder sb = new HeapObject.HeapStringBuilder(id, initial);
		objects.put(id, sb);
		return sb;
	}

	/**
	 * Replaces an existing heap object in place (used by constructors such as {@code String.<init>}).
	 */
	public void replaceObject(int heapId, @Nonnull HeapObject replacement) {
		objects.put(heapId, replacement);
	}

	@Nullable
	public HeapObject getObject(int heapId) {
		return objects.get(heapId);
	}

	@Nonnull
	public ColdValue getStaticField(@Nonnull FieldKey key) {
		return staticFields.getOrDefault(key, defaultValueForDesc(key.desc()));
	}

	public void putStaticField(@Nonnull FieldKey key, @Nonnull ColdValue value) {
		staticFields.put(key, value);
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
		return new ColdHeap(
				copiedObjects,
				new HashMap<>(staticFields),
				new HashSet<>(initializedClasses),
				nextId
		);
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
}
