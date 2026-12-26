package software.coley.coldspot.heap;

import jakarta.annotation.Nonnull;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.Provenance;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Virtualized object stored on {@link ColdHeap}.
 */
public sealed interface HeapObject permits
		HeapObject.HeapInstance,
		HeapObject.HeapArray,
		HeapObject.HeapString,
		HeapObject.HeapClass,
		HeapObject.HeapHandle,
		HeapObject.HeapMethodType,
		HeapObject.HeapLambda,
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
	 * Mutable class instance. The declaring class distinguishes shadowed fields.
	 */
	final class HeapInstance implements HeapObject {
		private final int id;
		private final String internalType;
		private final Map<FieldKey, ColdValue> fields;
		private boolean escaped;

		public HeapInstance(int id, @Nonnull String internalType) {
			this(id, internalType, new HashMap<>());
		}

		private HeapInstance(int id, @Nonnull String internalType, @Nonnull Map<FieldKey, ColdValue> fields) {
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
			return getField(internalType, name, desc);
		}

		@Nonnull
		public ColdValue getField(@Nonnull String owner, @Nonnull String name, @Nonnull String desc) {
			ColdValue value = fields.get(new FieldKey(owner, name, desc));
			if (value != null) return value;
			return escaped ? ColdValue.unknown(Type.getType(desc), Provenance.EMPTY)
					: ColdHeap.defaultValueForDesc(desc);
		}

		public void putField(@Nonnull String name, @Nonnull String desc, @Nonnull ColdValue value) {
			putField(internalType, name, desc, value);
		}

		public void putField(@Nonnull String owner, @Nonnull String name, @Nonnull String desc, @Nonnull ColdValue value) {
			fields.put(new FieldKey(owner, name, desc), ColdValue.narrow(value, desc));
		}

		void invalidate() {
			escaped = true;
			fields.clear();
		}

		@Nonnull
		@Override
		public HeapObject copy() {
			HeapInstance copy = new HeapInstance(id, internalType, new HashMap<>(fields));
			copy.escaped = escaped;
			return copy;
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

	/** Class literal, including arrays and primitive class tokens. */
	record HeapClass(int id, @Nonnull Type type) implements HeapObject {
		@Override
		public @Nonnull HeapObject copy() {
			return this;
		}
	}

	/** Symbolic ldc method handles and types. These do not contain host JVM capabilities. */
	record HeapHandle(int id, @Nonnull Handle target) implements HeapObject {
		@Override
		public @Nonnull HeapObject copy() {
			return this;
		}
	}

	record HeapMethodType(int id, @Nonnull Type type) implements HeapObject {
		@Override
		public @Nonnull HeapObject copy() {
			return this;
		}
	}

	/** A LambdaMetafactory call site bound to the values captured at creation. */
	record HeapLambda(int id, @Nonnull String name, @Nonnull String descriptor, @Nonnull Handle implementation,
	                  @Nonnull List<ColdValue> captures) implements HeapObject {
		public HeapLambda {
			captures = List.copyOf(captures);
		}

		@Override
		public @Nonnull HeapObject copy() {
			return this;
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
