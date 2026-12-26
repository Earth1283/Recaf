package software.coley.coldspot.value;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.analysis.Value;

import java.util.Objects;

/**
 * Abstract/concrete value lattice for ColdSpot execution.
 */
public sealed interface ColdValue extends Value permits
		ColdValue.ConcreteInt,
		ColdValue.ConcreteLong,
		ColdValue.ConcreteFloat,
		ColdValue.ConcreteDouble,
		ColdValue.AbstractInt,
		ColdValue.AbstractLong,
		ColdValue.ReturnAddress,
		ColdValue.NullRef,
		ColdValue.ObjectRef,
		ColdValue.UnknownValue {

	/**
	 * @return Computational kind of this value.
	 */
	@Nonnull
	ValueKind kind();

	@Override
	default int getSize() {
		return kind().category();
	}

	/**
	 * @return Provenance DAG of this value.
	 */
	@Nonnull
	Provenance provenance();

	/**
	 * @return {@code true} if this value represents a known concrete constant or object reference.
	 */
	default boolean isConcrete() {
		return !(this instanceof UnknownValue);
	}

	/**
	 * Returns a copy of this value with updated provenance.
	 *
	 * @param provenance
	 * 		New provenance.
	 *
	 * @return Copy with the given provenance.
	 */
	@Nonnull
	ColdValue withProvenance(@Nonnull Provenance provenance);

	/** Descriptor-correct top value, retaining the declared reference bound for objects and arrays. */
	@Nonnull
	static ColdValue unknown(@Nonnull Type type, @Nonnull Provenance provenance) {
		String bound = type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY ? type.getInternalName() : null;
		return new UnknownValue(ValueKind.fromAsmType(type), bound, provenance);
	}

	/** JVM narrowing on array/field stores and IRETURN. */
	@Nonnull
	static ColdValue narrow(@Nonnull ColdValue value, @Nonnull String descriptor) {
		if (value.kind() != ValueKind.INT) return value;
		IntDomain domain = switch (descriptor) {
			case "Z" -> IntDomain.fromValue(value).and(IntDomain.constant(1));
			case "B" -> IntDomain.fromValue(value).i2b();
			case "C" -> IntDomain.fromValue(value).i2c();
			case "S" -> IntDomain.fromValue(value).i2s();
			default -> null;
		};
		return domain == null ? value : ofIntDomain(domain, value.provenance());
	}

	/**
	 * Constructs the tightest {@link ColdValue} for an {@link IntDomain}.
	 */
	@Nonnull
	static ColdValue ofIntDomain(@Nonnull IntDomain domain, @Nonnull Provenance provenance) {
		Integer cst = domain.asConstant();
		if (cst != null) {
			return new ConcreteInt(cst, provenance);
		}
		if (domain.equals(IntDomain.TOP)) {
			return new UnknownValue(ValueKind.INT, null, provenance);
		}
		return new AbstractInt(domain, provenance);
	}

	/**
	 * Constructs the tightest {@link ColdValue} for a {@link LongDomain}.
	 */
	@Nonnull
	static ColdValue ofLongDomain(@Nonnull LongDomain domain, @Nonnull Provenance provenance) {
		Long cst = domain.asConstant();
		if (cst != null) {
			return new ConcreteLong(cst, provenance);
		}
		if (domain.equals(LongDomain.TOP)) {
			return new UnknownValue(ValueKind.LONG, null, provenance);
		}
		return new AbstractLong(domain, provenance);
	}

	/**
	 * Lattice join of two values of the same computational kind.
	 * Identical concrete values remain concrete with merged provenance;
	 * differing values widen to {@link AbstractInt}/{@link AbstractLong} or {@link UnknownValue} with merged provenance.
	 *
	 * @param a
	 * 		First value.
	 * @param b
	 * 		Second value.
	 *
	 * @return Joined lattice value.
	 */
	@Nonnull
	static ColdValue join(@Nonnull ColdValue a, @Nonnull ColdValue b) {
		Provenance merged = Provenance.merge(a.provenance(), b.provenance());
		if (a.kind() != b.kind()) {
			return new UnknownValue(a.kind(), null, merged);
		}
		if (a.kind() == ValueKind.INT) {
			return ofIntDomain(IntDomain.fromValue(a).join(IntDomain.fromValue(b)), merged);
		}
		if (a.kind() == ValueKind.LONG) {
			return ofLongDomain(LongDomain.fromValue(a).join(LongDomain.fromValue(b)), merged);
		}
		if (a instanceof ConcreteFloat fa && b instanceof ConcreteFloat fb
				&& Float.floatToRawIntBits(fa.value()) == Float.floatToRawIntBits(fb.value())) {
			return new ConcreteFloat(fa.value(), merged);
		}
		if (a instanceof ConcreteDouble da && b instanceof ConcreteDouble db
				&& Double.doubleToRawLongBits(da.value()) == Double.doubleToRawLongBits(db.value())) {
			return new ConcreteDouble(da.value(), merged);
		}
		if (a instanceof ReturnAddress ra && b instanceof ReturnAddress rb && ra.pc == rb.pc) {
			return new ReturnAddress(ra.pc, merged);
		}
		if (a instanceof NullRef && b instanceof NullRef) {
			return new NullRef(merged);
		}
		if (a instanceof ObjectRef oa && b instanceof ObjectRef ob && oa.heapId() == ob.heapId()
				&& oa.internalType().equals(ob.internalType())) {
			return new ObjectRef(oa.heapId(), oa.internalType(), merged);
		}
		boolean bothNonNull = a.kind() == ValueKind.REFERENCE && isGuaranteedNonNull(a) && isGuaranteedNonNull(b);
		String commonType = null;
		if (a instanceof ObjectRef oa && b instanceof ObjectRef ob && Objects.equals(oa.internalType(), ob.internalType())) {
			commonType = oa.internalType();
		} else if (a instanceof UnknownValue ua && b instanceof UnknownValue ub
				&& Objects.equals(ua.knownType(), ub.knownType())) {
			commonType = ua.knownType();
		} else if (a instanceof ObjectRef oa && b instanceof UnknownValue ub
				&& Objects.equals(oa.internalType(), ub.knownType())) {
			commonType = oa.internalType();
		} else if (a instanceof UnknownValue ua && b instanceof ObjectRef ob
				&& Objects.equals(ua.knownType(), ob.internalType())) {
			commonType = ob.internalType();
		}
		return new UnknownValue(a.kind(), commonType, bothNonNull, merged);
	}

	static boolean isGuaranteedNonNull(@Nonnull ColdValue value) {
		return value instanceof ObjectRef || (value instanceof UnknownValue u && u.nonNull());
	}

	/**
	 * Concrete 32-bit integer (also represents {@code boolean}, {@code byte}, {@code char}, {@code short}).
	 */
	record ConcreteInt(int value, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.INT;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new ConcreteInt(value, provenance);
		}
	}

	/**
	 * Concrete 64-bit integer.
	 */
	record ConcreteLong(long value, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.LONG;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new ConcreteLong(value, provenance);
		}
	}

	/**
	 * Concrete 32-bit IEEE 754 float.
	 */
	record ConcreteFloat(float value, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.FLOAT;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new ConcreteFloat(value, provenance);
		}
	}

	/**
	 * Concrete 64-bit IEEE 754 double.
	 */
	record ConcreteDouble(double value, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.DOUBLE;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new ConcreteDouble(value, provenance);
		}
	}

	/** The instruction following a legacy JSR. It is a category-one value, distinct from an object. */
	record ReturnAddress(int pc, @Nonnull Provenance provenance) implements ColdValue {
		@Override
		public @Nonnull ValueKind kind() {
			return ValueKind.RETURN_ADDRESS;
		}

		@Override
		public @Nonnull ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new ReturnAddress(pc, provenance);
		}
	}

	/**
	 * Concrete {@code null} reference.
	 */
	record NullRef(@Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.REFERENCE;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new NullRef(provenance);
		}
	}

	/**
	 * Reference to an object allocated on {@code ColdHeap}.
	 */
	record ObjectRef(int heapId, @Nonnull String internalType, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.REFERENCE;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new ObjectRef(heapId, internalType, provenance);
		}
	}

	/**
	 * Abstract 32-bit integer tracked with known bits and signed range.
	 */
	record AbstractInt(@Nonnull IntDomain domain, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.INT;
		}

		@Override
		public boolean isConcrete() {
			return false;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new AbstractInt(domain, provenance);
		}
	}

	/**
	 * Abstract 64-bit integer tracked with known bits and signed range.
	 */
	record AbstractLong(@Nonnull LongDomain domain, @Nonnull Provenance provenance) implements ColdValue {
		@Nonnull
		@Override
		public ValueKind kind() {
			return ValueKind.LONG;
		}

		@Override
		public boolean isConcrete() {
			return false;
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new AbstractLong(domain, provenance);
		}
	}

	/**
	 * Top/unknown value in the abstract lattice.
	 */
	record UnknownValue(
			@Nonnull ValueKind kind,
			@Nullable String knownType,
			boolean nonNull,
			@Nonnull Provenance provenance
	) implements ColdValue {
		public UnknownValue(@Nonnull ValueKind kind, @Nullable String knownType, @Nonnull Provenance provenance) {
			this(kind, knownType, false, provenance);
		}

		@Nonnull
		@Override
		public ColdValue withProvenance(@Nonnull Provenance provenance) {
			return new UnknownValue(kind, knownType, nonNull, provenance);
		}
	}
}
