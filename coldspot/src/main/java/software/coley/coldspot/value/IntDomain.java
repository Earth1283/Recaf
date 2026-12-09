package software.coley.coldspot.value;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;

/**
 * Combined Known-Bits + Signed-Interval abstract domain for 32-bit JVM {@code int} values.
 * <p>
 * Invariant: {@code (knownZeros & knownOnes) == 0} and {@code min <= max}.
 */
public record IntDomain(int knownZeros, int knownOnes, int min, int max) {
	/**
	 * Top element representing any 32-bit {@code int}.
	 */
	public static final IntDomain TOP = new IntDomain(0, 0, Integer.MIN_VALUE, Integer.MAX_VALUE);

	/**
	 * Creates a normalized {@link IntDomain}, tightening cross-invariants between
	 * known bits and the signed interval.
	 */
	@Nonnull
	public static IntDomain of(int knownZeros, int knownOnes, int min, int max) {
		if (min > max) {
			return TOP;
		}
		if (min == max) {
			return constant(min);
		}
		// Clear any conflicting bits defensively
		int conflict = knownZeros & knownOnes;
		if (conflict != 0) {
			knownZeros &= ~conflict;
			knownOnes &= ~conflict;
		}
		if ((knownZeros | knownOnes) == -1) {
			return constant(knownOnes);
		}

		// Known sign bit -> tighten signed interval
		if ((knownZeros & 0x80000000) != 0) {
			min = Math.max(min, Math.max(0, knownOnes));
			max = Math.min(max, ~knownZeros);
		} else if ((knownOnes & 0x80000000) != 0) {
			max = Math.min(max, Math.min(-1, ~knownZeros));
			min = Math.max(min, knownOnes);
		}

		if (min >= max) {
			return constant(min);
		}

		// Signed interval -> tighten known bits
		if (min >= 0) {
			knownZeros |= 0x80000000;
			if (max == 0) {
				return constant(0);
			}
			int mask = (Integer.highestOneBit(max) << 1) - 1;
			knownZeros |= ~mask;
		} else if (max < 0) {
			knownOnes |= 0x80000000;
		}

		if ((knownZeros | knownOnes) == -1) {
			return constant(knownOnes);
		}
		return new IntDomain(knownZeros, knownOnes, min, max);
	}

	@Nonnull
	public static IntDomain constant(int value) {
		return new IntDomain(~value, value, value, value);
	}

	@Nonnull
	public static IntDomain fromValue(@Nonnull ColdValue value) {
		if (value instanceof ColdValue.ConcreteInt ci) {
			return constant(ci.value());
		}
		if (value instanceof ColdValue.AbstractInt ai) {
			return ai.domain();
		}
		return TOP;
	}

	public boolean isConstant() {
		return min == max;
	}

	@Nullable
	public Integer asConstant() {
		return min == max ? min : null;
	}

	@Nonnull
	public IntDomain join(@Nonnull IntDomain other) {
		return of(
				knownZeros & other.knownZeros,
				knownOnes & other.knownOnes,
				Math.min(min, other.min),
				Math.max(max, other.max)
		);
	}

	@Nonnull
	public IntDomain and(@Nonnull IntDomain b) {
		int zeros = knownZeros | b.knownZeros;
		int ones = knownOnes & b.knownOnes;
		int lo = Integer.MIN_VALUE;
		int hi = Integer.MAX_VALUE;
		if ((zeros & 0x80000000) != 0) {
			lo = Math.max(0, ones);
			hi = ~zeros;
		}
		return of(zeros, ones, lo, hi);
	}

	@Nonnull
	public IntDomain or(@Nonnull IntDomain b) {
		int zeros = knownZeros & b.knownZeros;
		int ones = knownOnes | b.knownOnes;
		int lo = Integer.MIN_VALUE;
		int hi = Integer.MAX_VALUE;
		if ((zeros & 0x80000000) != 0) {
			lo = Math.max(0, ones);
			hi = ~zeros;
		}
		return of(zeros, ones, lo, hi);
	}

	@Nonnull
	public IntDomain xor(@Nonnull IntDomain b) {
		int zeros = (knownZeros & b.knownZeros) | (knownOnes & b.knownOnes);
		int ones = (knownZeros & b.knownOnes) | (knownOnes & b.knownZeros);
		return of(zeros, ones, Integer.MIN_VALUE, Integer.MAX_VALUE);
	}

	@Nonnull
	public IntDomain shl(@Nonnull IntDomain shift) {
		Integer sObj = shift.asConstant();
		if (sObj == null) {
			return TOP;
		}
		int s = sObj & 31;
		if (s == 0) {
			return this;
		}
		int lowZeros = (1 << s) - 1;
		int zeros = (knownZeros << s) | lowZeros;
		int ones = knownOnes << s;
		long lo = (long) min << s;
		long hi = (long) max << s;
		int rMin = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) lo : Integer.MIN_VALUE;
		int rMax = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) hi : Integer.MAX_VALUE;
		return of(zeros, ones, rMin, rMax);
	}

	@Nonnull
	public IntDomain shr(@Nonnull IntDomain shift) {
		Integer sObj = shift.asConstant();
		if (sObj == null) {
			return TOP;
		}
		int s = sObj & 31;
		if (s == 0) {
			return this;
		}
		return of(knownZeros >> s, knownOnes >> s, min >> s, max >> s);
	}

	@Nonnull
	public IntDomain ushr(@Nonnull IntDomain shift) {
		Integer sObj = shift.asConstant();
		if (sObj == null) {
			return TOP;
		}
		int s = sObj & 31;
		if (s == 0) {
			return this;
		}
		int highZeros = ~(-1 >>> s);
		int zeros = (knownZeros >>> s) | highZeros;
		int ones = knownOnes >>> s;
		int rMin = min >= 0 ? (min >>> s) : 0;
		int rMax = min >= 0 ? (max >>> s) : (-1 >>> s);
		return of(zeros, ones, rMin, rMax);
	}

	@Nonnull
	public IntDomain add(@Nonnull IntDomain b) {
		int unknownA = ~(knownZeros | knownOnes);
		int unknownB = ~(b.knownZeros | b.knownOnes);
		int aMin = knownOnes;
		int aMax = ~knownZeros;
		int bMin = b.knownOnes;
		int bMax = ~b.knownZeros;
		int sumMin = aMin + bMin;
		int sumMax = aMax + bMax;
		int unknown = unknownA | unknownB | (sumMin ^ sumMax);
		int ones = sumMin & ~unknown;
		int zeros = ~sumMin & ~unknown;

		long lo = (long) min + b.min;
		long hi = (long) max + b.max;
		int rMin = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) lo : Integer.MIN_VALUE;
		int rMax = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) hi : Integer.MAX_VALUE;
		return of(zeros, ones, rMin, rMax);
	}

	@Nonnull
	public IntDomain sub(@Nonnull IntDomain b) {
		int unknownA = ~(knownZeros | knownOnes);
		int unknownB = ~(b.knownZeros | b.knownOnes);
		int aMin = knownOnes;
		int aMax = ~knownZeros;
		int bMin = b.knownOnes;
		int bMax = ~b.knownZeros;
		int diffMin = aMin - bMax;
		int diffMax = aMax - bMin;
		int unknown = unknownA | unknownB | (diffMin ^ diffMax);
		int ones = diffMin & ~unknown;
		int zeros = ~diffMin & ~unknown;

		long lo = (long) min - b.max;
		long hi = (long) max - b.min;
		int rMin = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) lo : Integer.MIN_VALUE;
		int rMax = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) hi : Integer.MAX_VALUE;
		return of(zeros, ones, rMin, rMax);
	}

	@Nonnull
	public IntDomain neg() {
		return constant(0).sub(this);
	}

	@Nonnull
	public IntDomain mul(@Nonnull IntDomain b) {
		if ((isConstant() && min == 0) || (b.isConstant() && b.min == 0)) {
			return constant(0);
		}
		int tzA = Integer.numberOfTrailingZeros(~knownZeros);
		int tzB = Integer.numberOfTrailingZeros(~b.knownZeros);
		int tz = Math.min(32, tzA + tzB);
		int zeros = tz == 32 ? -1 : (1 << tz) - 1;

		long p1 = (long) min * b.min;
		long p2 = (long) min * b.max;
		long p3 = (long) max * b.min;
		long p4 = (long) max * b.max;
		long lo = Math.min(Math.min(p1, p2), Math.min(p3, p4));
		long hi = Math.max(Math.max(p1, p2), Math.max(p3, p4));
		int rMin = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) lo : Integer.MIN_VALUE;
		int rMax = (lo >= Integer.MIN_VALUE && hi <= Integer.MAX_VALUE) ? (int) hi : Integer.MAX_VALUE;
		return of(zeros, 0, rMin, rMax);
	}

	@Nonnull
	public IntDomain i2b() {
		if (min >= Byte.MIN_VALUE && max <= Byte.MAX_VALUE) {
			return this;
		}
		int lowZeros = knownZeros & 0xFF;
		int lowOnes = knownOnes & 0xFF;
		int zeros = lowZeros | ((lowZeros & 0x80) != 0 ? 0xFFFFFF00 : 0);
		int ones = lowOnes | ((lowOnes & 0x80) != 0 ? 0xFFFFFF00 : 0);
		return of(zeros, ones, Byte.MIN_VALUE, Byte.MAX_VALUE);
	}

	@Nonnull
	public IntDomain i2c() {
		if (min >= Character.MIN_VALUE && max <= Character.MAX_VALUE) {
			return this;
		}
		int zeros = (knownZeros & 0xFFFF) | 0xFFFF0000;
		int ones = knownOnes & 0xFFFF;
		return of(zeros, ones, Character.MIN_VALUE, Character.MAX_VALUE);
	}

	@Nonnull
	public IntDomain i2s() {
		if (min >= Short.MIN_VALUE && max <= Short.MAX_VALUE) {
			return this;
		}
		int lowZeros = knownZeros & 0xFFFF;
		int lowOnes = knownOnes & 0xFFFF;
		int zeros = lowZeros | ((lowZeros & 0x8000) != 0 ? 0xFFFF0000 : 0);
		int ones = lowOnes | ((lowOnes & 0x8000) != 0 ? 0xFFFF0000 : 0);
		return of(zeros, ones, Short.MIN_VALUE, Short.MAX_VALUE);
	}

	@Nonnull
	public LongDomain toLongDomain() {
		long z = (knownZeros & 0xFFFFFFFFL) | ((knownZeros & 0x80000000) != 0 ? 0xFFFFFFFF00000000L : 0L);
		long o = (knownOnes & 0xFFFFFFFFL) | ((knownOnes & 0x80000000) != 0 ? 0xFFFFFFFF00000000L : 0L);
		return LongDomain.of(z, o, min, max);
	}
}
