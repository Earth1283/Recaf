package software.coley.coldspot.value;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;

/**
 * Combined Known-Bits + Signed-Interval abstract domain for 64-bit JVM {@code long} values.
 */
public record LongDomain(long knownZeros, long knownOnes, long min, long max) {
	/**
	 * Top element representing any 64-bit {@code long}.
	 */
	public static final LongDomain TOP = new LongDomain(0L, 0L, Long.MIN_VALUE, Long.MAX_VALUE);

	@Nonnull
	public static LongDomain of(long knownZeros, long knownOnes, long min, long max) {
		if (min > max) {
			return TOP;
		}
		if (min == max) {
			return constant(min);
		}
		long conflict = knownZeros & knownOnes;
		if (conflict != 0L) {
			knownZeros &= ~conflict;
			knownOnes &= ~conflict;
		}
		if ((knownZeros | knownOnes) == -1L) {
			return constant(knownOnes);
		}

		if ((knownZeros & 0x8000000000000000L) != 0L) {
			min = Math.max(min, Math.max(0L, knownOnes));
			max = Math.min(max, ~knownZeros);
		} else if ((knownOnes & 0x8000000000000000L) != 0L) {
			max = Math.min(max, Math.min(-1L, ~knownZeros));
			min = Math.max(min, knownOnes);
		}

		if (min >= max) {
			return constant(min);
		}

		if (min >= 0L) {
			knownZeros |= 0x8000000000000000L;
			if (max == 0L) {
				return constant(0L);
			}
			long mask = (Long.highestOneBit(max) << 1) - 1L;
			knownZeros |= ~mask;
		} else if (max < 0L) {
			knownOnes |= 0x8000000000000000L;
		}

		if ((knownZeros | knownOnes) == -1L) {
			return constant(knownOnes);
		}
		return new LongDomain(knownZeros, knownOnes, min, max);
	}

	@Nonnull
	public static LongDomain constant(long value) {
		return new LongDomain(~value, value, value, value);
	}

	@Nonnull
	public static LongDomain fromValue(@Nonnull ColdValue value) {
		if (value instanceof ColdValue.ConcreteLong cl) {
			return constant(cl.value());
		}
		if (value instanceof ColdValue.AbstractLong al) {
			return al.domain();
		}
		return TOP;
	}

	public boolean isConstant() {
		return min == max;
	}

	@Nullable
	public Long asConstant() {
		return min == max ? min : null;
	}

	@Nonnull
	public LongDomain join(@Nonnull LongDomain other) {
		return of(
				knownZeros & other.knownZeros,
				knownOnes & other.knownOnes,
				Math.min(min, other.min),
				Math.max(max, other.max)
		);
	}

	@Nonnull
	public LongDomain and(@Nonnull LongDomain b) {
		long zeros = knownZeros | b.knownZeros;
		long ones = knownOnes & b.knownOnes;
		long lo = Long.MIN_VALUE;
		long hi = Long.MAX_VALUE;
		if ((zeros & 0x8000000000000000L) != 0L) {
			lo = Math.max(0L, ones);
			hi = ~zeros;
		}
		return of(zeros, ones, lo, hi);
	}

	@Nonnull
	public LongDomain or(@Nonnull LongDomain b) {
		long zeros = knownZeros & b.knownZeros;
		long ones = knownOnes | b.knownOnes;
		long lo = Long.MIN_VALUE;
		long hi = Long.MAX_VALUE;
		if ((zeros & 0x8000000000000000L) != 0L) {
			lo = Math.max(0L, ones);
			hi = ~zeros;
		}
		return of(zeros, ones, lo, hi);
	}

	@Nonnull
	public LongDomain xor(@Nonnull LongDomain b) {
		long zeros = (knownZeros & b.knownZeros) | (knownOnes & b.knownOnes);
		long ones = (knownZeros & b.knownOnes) | (knownOnes & b.knownZeros);
		return of(zeros, ones, Long.MIN_VALUE, Long.MAX_VALUE);
	}

	@Nonnull
	public LongDomain shl(@Nonnull IntDomain shift) {
		Integer sObj = shift.asConstant();
		if (sObj == null) {
			return TOP;
		}
		int s = sObj & 63;
		if (s == 0) {
			return this;
		}
		long lowZeros = (1L << s) - 1L;
		long zeros = (knownZeros << s) | lowZeros;
		long ones = knownOnes << s;
		return of(zeros, ones, Long.MIN_VALUE, Long.MAX_VALUE);
	}

	@Nonnull
	public LongDomain shr(@Nonnull IntDomain shift) {
		Integer sObj = shift.asConstant();
		if (sObj == null) {
			return TOP;
		}
		int s = sObj & 63;
		if (s == 0) {
			return this;
		}
		return of(knownZeros >> s, knownOnes >> s, min >> s, max >> s);
	}

	@Nonnull
	public LongDomain ushr(@Nonnull IntDomain shift) {
		Integer sObj = shift.asConstant();
		if (sObj == null) {
			return TOP;
		}
		int s = sObj & 63;
		if (s == 0) {
			return this;
		}
		long highZeros = ~(-1L >>> s);
		long zeros = (knownZeros >>> s) | highZeros;
		long ones = knownOnes >>> s;
		long rMin = min >= 0L ? (min >>> s) : 0L;
		long rMax = min >= 0L ? (max >>> s) : (-1L >>> s);
		return of(zeros, ones, rMin, rMax);
	}

	@Nonnull
	public LongDomain add(@Nonnull LongDomain b) {
		long unknownA = ~(knownZeros | knownOnes);
		long unknownB = ~(b.knownZeros | b.knownOnes);
		long aMin = knownOnes;
		long aMax = ~knownZeros;
		long bMin = b.knownOnes;
		long bMax = ~b.knownZeros;
		long sumMin = aMin + bMin;
		long sumMax = aMax + bMax;
		long unknown = unknownA | unknownB | (sumMin ^ sumMax);
		long ones = sumMin & ~unknown;
		long zeros = ~sumMin & ~unknown;
		return of(zeros, ones, Long.MIN_VALUE, Long.MAX_VALUE);
	}

	@Nonnull
	public LongDomain sub(@Nonnull LongDomain b) {
		long unknownA = ~(knownZeros | knownOnes);
		long unknownB = ~(b.knownZeros | b.knownOnes);
		long aMin = knownOnes;
		long aMax = ~knownZeros;
		long bMin = b.knownOnes;
		long bMax = ~b.knownZeros;
		long diffMin = aMin - bMax;
		long diffMax = aMax - bMin;
		long unknown = unknownA | unknownB | (diffMin ^ diffMax);
		long ones = diffMin & ~unknown;
		long zeros = ~diffMin & ~unknown;
		return of(zeros, ones, Long.MIN_VALUE, Long.MAX_VALUE);
	}

	@Nonnull
	public LongDomain neg() {
		return constant(0L).sub(this);
	}

	@Nonnull
	public LongDomain mul(@Nonnull LongDomain b) {
		if ((isConstant() && min == 0L) || (b.isConstant() && b.min == 0L)) {
			return constant(0L);
		}
		int tzA = Long.numberOfTrailingZeros(~knownZeros);
		int tzB = Long.numberOfTrailingZeros(~b.knownZeros);
		int tz = Math.min(64, tzA + tzB);
		long zeros = tz == 64 ? -1L : (1L << tz) - 1L;
		return of(zeros, 0L, Long.MIN_VALUE, Long.MAX_VALUE);
	}

	@Nonnull
	public LongDomain div(@Nonnull LongDomain divisor) {
		Long dObj = divisor.asConstant();
		if (dObj == null || dObj == 0L) {
			return TOP;
		}
		long d = dObj;
		if (d > 0L) {
			return of(0L, 0L, min / d, max / d);
		}
		if (d != -1L || min > Long.MIN_VALUE) {
			return of(0L, 0L, max / d, min / d);
		}
		return TOP;
	}

	@Nonnull
	public LongDomain rem(@Nonnull LongDomain divisor) {
		Long dObj = divisor.asConstant();
		if (dObj == null || dObj == 0L) {
			return TOP;
		}
		long d = dObj;
		if (d == Long.MIN_VALUE) {
			if (min >= 0L) {
				return of(0L, 0L, 0L, max);
			}
			if (max <= 0L) {
				return of(0L, 0L, min == Long.MIN_VALUE ? Long.MIN_VALUE + 1L : min, 0L);
			}
			return TOP;
		}
		long absD = Math.abs(d);
		long maxRem = absD - 1L;
		if (min >= 0L) {
			return of(0L, 0L, 0L, Math.min(max, maxRem));
		}
		if (max <= 0L) {
			return of(0L, 0L, Math.max(min, -maxRem), 0L);
		}
		return of(0L, 0L, -maxRem, maxRem);
	}

	@Nonnull
	public IntDomain toIntDomain() {
		int rMin = (min >= Integer.MIN_VALUE && max <= Integer.MAX_VALUE) ? (int) min : Integer.MIN_VALUE;
		int rMax = (min >= Integer.MIN_VALUE && max <= Integer.MAX_VALUE) ? (int) max : Integer.MAX_VALUE;
		return IntDomain.of((int) knownZeros, (int) knownOnes, rMin, rMax);
	}
}
