package software.coley.coldspot.heap;

import jakarta.annotation.Nonnull;
import software.coley.coldspot.value.ColdValue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Virtualized object stored on {@link ColdHeap}.
 */
public sealed interface HeapObject permits
		HeapObject.HeapInstance,
		HeapObject.HeapArray,
		HeapObject.HeapString,
		HeapObject.HeapStringBuilder {

	/**
	 * @return Unique heap identifier.
	 */
	int id();

	/**
	 * @return Deep copy of this heap object for path forking.
	 */
	@Nonnull
	HeapObject copy();

	/**
	 * Mutable class instance with field storage keyed by {@code name + ":" + desc}.
	 */
	final class HeapInstance implements HeapObject {
		private final int id;
		private final String internalType;
		private final Map<String, ColdValue> fields;

		public HeapInstance(int id, @Nonnull String internalType) {
			this(id, internalType, new HashMap<>());
		}

		private HeapInstance(int id, @Nonnull String internalType, @Nonnull Map<String, ColdValue> fields) {
			this.id = id;
			this.internalType = internalType;
			this.fields = fields;
		}

		@Override
		public int id() {
			return id;
		}

		@Nonnull
		public String internalType() {
			return internalType;
		}

		@Nonnull
		public ColdValue getField(@Nonnull String name, @Nonnull String desc) {
			return fields.getOrDefault(name + ":" + desc, ColdHeap.defaultValueForDesc(desc));
		}

		public void putField(@Nonnull String name, @Nonnull String desc, @Nonnull ColdValue value) {
			fields.put(name + ":" + desc, value);
		}

		@Nonnull
		@Override
		public HeapObject copy() {
			return new HeapInstance(id, internalType, new HashMap<>(fields));
		}
	}

	/**
	 * Mutable array instance.
	 */
	final class HeapArray implements HeapObject {
		private final int id;
		private final String elementType;
		private final ColdValue[] elements;

		public HeapArray(int id, @Nonnull String elementType, int length) {
			this.id = id;
			this.elementType = elementType;
			this.elements = new ColdValue[length];
			ColdValue def = ColdHeap.defaultValueForDesc(elementType);
			Arrays.fill(this.elements, def);
		}

		private HeapArray(int id, @Nonnull String elementType, @Nonnull ColdValue[] elements) {
			this.id = id;
			this.elementType = elementType;
			this.elements = elements;
		}

		@Override
		public int id() {
			return id;
		}

		@Nonnull
		public String elementType() {
			return elementType;
		}

		public int length() {
			return elements.length;
		}

		@Nonnull
		public ColdValue[] elements() {
			return elements;
		}

		@Nonnull
		@Override
		public HeapObject copy() {
			return new HeapArray(id, elementType, Arrays.copyOf(elements, elements.length));
		}
	}

	/**
	 * Immutable virtual {@code java/lang/String}.
	 */
	record HeapString(int id, @Nonnull String value) implements HeapObject {
		@Nonnull
		@Override
		public HeapObject copy() {
			return this;
		}
	}

	/**
	 * Mutable virtual {@code java/lang/StringBuilder}.
	 */
	final class HeapStringBuilder implements HeapObject {
		private final int id;
		private final StringBuilder buffer;
		private boolean unknown;

		public HeapStringBuilder(int id, @Nonnull String initial) {
			this.id = id;
			this.buffer = new StringBuilder(initial);
			this.unknown = false;
		}

		private HeapStringBuilder(int id, @Nonnull StringBuilder buffer, boolean unknown) {
			this.id = id;
			this.buffer = buffer;
			this.unknown = unknown;
		}

		@Override
		public int id() {
			return id;
		}

		@Nonnull
		public StringBuilder buffer() {
			return buffer;
		}

		public boolean isUnknown() {
			return unknown;
		}

		public void markUnknown() {
			this.unknown = true;
		}

		@Nonnull
		@Override
		public HeapObject copy() {
			return new HeapStringBuilder(id, new StringBuilder(buffer), unknown);
		}
	}
}
