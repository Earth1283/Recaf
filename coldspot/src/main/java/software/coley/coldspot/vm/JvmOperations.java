package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.IntDomain;
import software.coley.coldspot.value.LongDomain;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/** Arithmetic and branch transfer functions shared by path execution and fixed-point analysis. */
final class JvmOperations {
	private JvmOperations() {}

	@Nonnull
	static ColdValue evalIntBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull Provenance p) {
		IntDomain da = IntDomain.fromValue(a);
		IntDomain db = IntDomain.fromValue(b);
		if (da.isConstant() && db.isConstant()) {
			int x = da.min();
			int y = db.min();
			return switch (opcode) {
				case Opcodes.IADD -> new ColdValue.ConcreteInt(x + y, p);
				case Opcodes.ISUB -> new ColdValue.ConcreteInt(x - y, p);
				case Opcodes.IMUL -> new ColdValue.ConcreteInt(x * y, p);
				case Opcodes.IDIV -> y == 0
						? new ColdValue.UnknownValue(ValueKind.INT, null, p)
						: new ColdValue.ConcreteInt(x / y, p);
				case Opcodes.IREM -> y == 0
						? new ColdValue.UnknownValue(ValueKind.INT, null, p)
						: new ColdValue.ConcreteInt(x % y, p);
				case Opcodes.ISHL -> new ColdValue.ConcreteInt(x << y, p);
				case Opcodes.ISHR -> new ColdValue.ConcreteInt(x >> y, p);
				case Opcodes.IUSHR -> new ColdValue.ConcreteInt(x >>> y, p);
				case Opcodes.IAND -> new ColdValue.ConcreteInt(x & y, p);
				case Opcodes.IOR -> new ColdValue.ConcreteInt(x | y, p);
				case Opcodes.IXOR -> new ColdValue.ConcreteInt(x ^ y, p);
				default -> new ColdValue.UnknownValue(ValueKind.INT, null, p);
			};
		}
		IntDomain result = switch (opcode) {
			case Opcodes.IADD -> da.add(db);
			case Opcodes.ISUB -> da.sub(db);
			case Opcodes.IMUL -> da.mul(db);
			case Opcodes.IDIV -> da.div(db);
			case Opcodes.IREM -> da.rem(db);
			case Opcodes.ISHL -> da.shl(db);
			case Opcodes.ISHR -> da.shr(db);
			case Opcodes.IUSHR -> da.ushr(db);
			case Opcodes.IAND -> da.and(db);
			case Opcodes.IOR -> da.or(db);
			case Opcodes.IXOR -> da.xor(db);
			default -> IntDomain.TOP;
		};
		return ColdValue.ofIntDomain(result, p);
	}

	@Nonnull
	static ColdValue evalLongBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull Provenance p) {
		LongDomain da = LongDomain.fromValue(a);
		if (opcode == Opcodes.LSHL || opcode == Opcodes.LSHR || opcode == Opcodes.LUSHR) {
			IntDomain shift = IntDomain.fromValue(b);
			if (da.isConstant() && shift.isConstant()) {
				long x = da.min();
				int y = shift.min();
				return switch (opcode) {
					case Opcodes.LSHL -> new ColdValue.ConcreteLong(x << y, p);
					case Opcodes.LSHR -> new ColdValue.ConcreteLong(x >> y, p);
					case Opcodes.LUSHR -> new ColdValue.ConcreteLong(x >>> y, p);
					default -> new ColdValue.UnknownValue(ValueKind.LONG, null, p);
				};
			}
			LongDomain res = switch (opcode) {
				case Opcodes.LSHL -> da.shl(shift);
				case Opcodes.LSHR -> da.shr(shift);
				case Opcodes.LUSHR -> da.ushr(shift);
				default -> LongDomain.TOP;
			};
			return ColdValue.ofLongDomain(res, p);
		}
		LongDomain db = LongDomain.fromValue(b);
		if (da.isConstant() && db.isConstant()) {
			long x = da.min();
			long y = db.min();
			return switch (opcode) {
				case Opcodes.LADD -> new ColdValue.ConcreteLong(x + y, p);
				case Opcodes.LSUB -> new ColdValue.ConcreteLong(x - y, p);
				case Opcodes.LMUL -> new ColdValue.ConcreteLong(x * y, p);
				case Opcodes.LDIV -> y == 0L
						? new ColdValue.UnknownValue(ValueKind.LONG, null, p)
						: new ColdValue.ConcreteLong(x / y, p);
				case Opcodes.LREM -> y == 0L
						? new ColdValue.UnknownValue(ValueKind.LONG, null, p)
						: new ColdValue.ConcreteLong(x % y, p);
				case Opcodes.LAND -> new ColdValue.ConcreteLong(x & y, p);
				case Opcodes.LOR -> new ColdValue.ConcreteLong(x | y, p);
				case Opcodes.LXOR -> new ColdValue.ConcreteLong(x ^ y, p);
				default -> new ColdValue.UnknownValue(ValueKind.LONG, null, p);
			};
		}
		LongDomain result = switch (opcode) {
			case Opcodes.LADD -> da.add(db);
			case Opcodes.LSUB -> da.sub(db);
			case Opcodes.LMUL -> da.mul(db);
			case Opcodes.LDIV -> da.div(db);
			case Opcodes.LREM -> da.rem(db);
			case Opcodes.LAND -> da.and(db);
			case Opcodes.LOR -> da.or(db);
			case Opcodes.LXOR -> da.xor(db);
			default -> LongDomain.TOP;
		};
		return ColdValue.ofLongDomain(result, p);
	}

	@Nonnull
	static ColdValue evalFloatBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull Provenance p) {
		if (a instanceof ColdValue.ConcreteFloat fa && b instanceof ColdValue.ConcreteFloat fb) {
			float x = fa.value();
			float y = fb.value();
			return switch (opcode) {
				case Opcodes.FADD -> new ColdValue.ConcreteFloat(x + y, p);
				case Opcodes.FSUB -> new ColdValue.ConcreteFloat(x - y, p);
				case Opcodes.FMUL -> new ColdValue.ConcreteFloat(x * y, p);
				case Opcodes.FDIV -> new ColdValue.ConcreteFloat(x / y, p);
				case Opcodes.FREM -> new ColdValue.ConcreteFloat(x % y, p);
				default -> new ColdValue.UnknownValue(ValueKind.FLOAT, null, p);
			};
		}
		return new ColdValue.UnknownValue(ValueKind.FLOAT, null, p);
	}

	@Nonnull
	static ColdValue evalDoubleBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull Provenance p) {
		if (a instanceof ColdValue.ConcreteDouble da && b instanceof ColdValue.ConcreteDouble db) {
			double x = da.value();
			double y = db.value();
			return switch (opcode) {
				case Opcodes.DADD -> new ColdValue.ConcreteDouble(x + y, p);
				case Opcodes.DSUB -> new ColdValue.ConcreteDouble(x - y, p);
				case Opcodes.DMUL -> new ColdValue.ConcreteDouble(x * y, p);
				case Opcodes.DDIV -> new ColdValue.ConcreteDouble(x / y, p);
				case Opcodes.DREM -> new ColdValue.ConcreteDouble(x % y, p);
				default -> new ColdValue.UnknownValue(ValueKind.DOUBLE, null, p);
			};
		}
		return new ColdValue.UnknownValue(ValueKind.DOUBLE, null, p);
	}

	@Nonnull
	static ColdValue evalConversion(int opcode, @Nonnull ColdValue a, @Nonnull Provenance p) {
		return switch (opcode) {
			case Opcodes.I2L -> ColdValue.ofLongDomain(IntDomain.fromValue(a).toLongDomain(), p);
			case Opcodes.I2F -> a instanceof ColdValue.ConcreteInt i
					? new ColdValue.ConcreteFloat(i.value(), p)
					: new ColdValue.UnknownValue(ValueKind.FLOAT, null, p);
			case Opcodes.I2D -> a instanceof ColdValue.ConcreteInt i
					? new ColdValue.ConcreteDouble(i.value(), p)
					: new ColdValue.UnknownValue(ValueKind.DOUBLE, null, p);
			case Opcodes.L2I -> ColdValue.ofIntDomain(LongDomain.fromValue(a).toIntDomain(), p);
			case Opcodes.L2F -> a instanceof ColdValue.ConcreteLong l
					? new ColdValue.ConcreteFloat((float) l.value(), p)
					: new ColdValue.UnknownValue(ValueKind.FLOAT, null, p);
			case Opcodes.L2D -> a instanceof ColdValue.ConcreteLong l
					? new ColdValue.ConcreteDouble((double) l.value(), p)
					: new ColdValue.UnknownValue(ValueKind.DOUBLE, null, p);
			case Opcodes.F2I -> a instanceof ColdValue.ConcreteFloat f
					? new ColdValue.ConcreteInt((int) f.value(), p)
					: new ColdValue.UnknownValue(ValueKind.INT, null, p);
			case Opcodes.F2L -> a instanceof ColdValue.ConcreteFloat f
					? new ColdValue.ConcreteLong((long) f.value(), p)
					: new ColdValue.UnknownValue(ValueKind.LONG, null, p);
			case Opcodes.F2D -> a instanceof ColdValue.ConcreteFloat f
					? new ColdValue.ConcreteDouble(f.value(), p)
					: new ColdValue.UnknownValue(ValueKind.DOUBLE, null, p);
			case Opcodes.D2I -> a instanceof ColdValue.ConcreteDouble d
					? new ColdValue.ConcreteInt((int) d.value(), p)
					: new ColdValue.UnknownValue(ValueKind.INT, null, p);
			case Opcodes.D2L -> a instanceof ColdValue.ConcreteDouble d
					? new ColdValue.ConcreteLong((long) d.value(), p)
					: new ColdValue.UnknownValue(ValueKind.LONG, null, p);
			case Opcodes.D2F -> a instanceof ColdValue.ConcreteDouble d
					? new ColdValue.ConcreteFloat((float) d.value(), p)
					: new ColdValue.UnknownValue(ValueKind.FLOAT, null, p);
			case Opcodes.I2B -> ColdValue.ofIntDomain(IntDomain.fromValue(a).i2b(), p);
			case Opcodes.I2C -> ColdValue.ofIntDomain(IntDomain.fromValue(a).i2c(), p);
			case Opcodes.I2S -> ColdValue.ofIntDomain(IntDomain.fromValue(a).i2s(), p);
			default -> new ColdValue.UnknownValue(ValueKind.INT, null, p);
		};
	}

	@Nonnull
	static ColdValue evalComparison(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull Provenance p) {
		if (opcode == Opcodes.LCMP) {
			LongDomain la = LongDomain.fromValue(a);
			LongDomain lb = LongDomain.fromValue(b);
			if (la.max() < lb.min()) {
				return new ColdValue.ConcreteInt(-1, p);
			}
			if (la.min() > lb.max()) {
				return new ColdValue.ConcreteInt(1, p);
			}
			if (la.isConstant() && lb.isConstant() && la.min() == lb.min()) {
				return new ColdValue.ConcreteInt(0, p);
			}
			boolean bitsConflict = ((la.knownOnes() & lb.knownZeros()) | (la.knownZeros() & lb.knownOnes())) != 0L;
			if (bitsConflict) {
				// Result is either -1 or +1, both of which have LSB = 1 (non-zero)
				return ColdValue.ofIntDomain(IntDomain.of(0, 1, -1, 1), p);
			}
			return new ColdValue.UnknownValue(ValueKind.INT, null, p);
		}
		if ((opcode == Opcodes.FCMPL || opcode == Opcodes.FCMPG)
				&& a instanceof ColdValue.ConcreteFloat fa && b instanceof ColdValue.ConcreteFloat fb) {
			float x = fa.value();
			float y = fb.value();
			int res = (Float.isNaN(x) || Float.isNaN(y))
					? (opcode == Opcodes.FCMPG ? 1 : -1)
					: x == y ? 0 : x < y ? -1 : 1;
			return new ColdValue.ConcreteInt(res, p);
		}
		if ((opcode == Opcodes.DCMPL || opcode == Opcodes.DCMPG)
				&& a instanceof ColdValue.ConcreteDouble da && b instanceof ColdValue.ConcreteDouble db) {
			double x = da.value();
			double y = db.value();
			int res = (Double.isNaN(x) || Double.isNaN(y))
					? (opcode == Opcodes.DCMPG ? 1 : -1)
					: x == y ? 0 : x < y ? -1 : 1;
			return new ColdValue.ConcreteInt(res, p);
		}
		return new ColdValue.UnknownValue(ValueKind.INT, null, p);
	}

	@Nullable
	static Boolean evalUnaryJump(int opcode, @Nonnull ColdValue a) {
		if (opcode == Opcodes.IFNULL) {
			if (a instanceof ColdValue.NullRef) return Boolean.TRUE;
			if (a instanceof ColdValue.ObjectRef) return Boolean.FALSE;
			if (a instanceof ColdValue.UnknownValue u && u.nonNull()) return Boolean.FALSE;
			return null;
		}
		if (opcode == Opcodes.IFNONNULL) {
			if (a instanceof ColdValue.NullRef) return Boolean.FALSE;
			if (a instanceof ColdValue.ObjectRef) return Boolean.TRUE;
			if (a instanceof ColdValue.UnknownValue u && u.nonNull()) return Boolean.TRUE;
			return null;
		}
		IntDomain d = IntDomain.fromValue(a);
		return switch (opcode) {
			case Opcodes.IFEQ -> {
				if (d.isConstant()) yield d.min() == 0;
				if (d.knownOnes() != 0 || d.min() > 0 || d.max() < 0) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IFNE -> {
				if (d.isConstant()) yield d.min() != 0;
				if (d.knownOnes() != 0 || d.min() > 0 || d.max() < 0) yield Boolean.TRUE;
				yield null;
			}
			case Opcodes.IFLT -> {
				if (d.max() < 0) yield Boolean.TRUE;
				if (d.min() >= 0) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IFGE -> {
				if (d.min() >= 0) yield Boolean.TRUE;
				if (d.max() < 0) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IFGT -> {
				if (d.min() > 0) yield Boolean.TRUE;
				if (d.max() <= 0) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IFLE -> {
				if (d.max() <= 0) yield Boolean.TRUE;
				if (d.min() > 0) yield Boolean.FALSE;
				yield null;
			}
			default -> null;
		};
	}

	@Nullable
	static Boolean evalBinaryJump(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b) {
		if (opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE) {
			boolean eq = opcode == Opcodes.IF_ACMPEQ;
			if (a instanceof ColdValue.NullRef && b instanceof ColdValue.NullRef) return eq;
			boolean aNonNull = a instanceof ColdValue.ObjectRef || (a instanceof ColdValue.UnknownValue u && u.nonNull());
			boolean bNonNull = b instanceof ColdValue.ObjectRef || (b instanceof ColdValue.UnknownValue u && u.nonNull());
			if ((a instanceof ColdValue.NullRef && bNonNull) || (aNonNull && b instanceof ColdValue.NullRef)) {
				return !eq;
			}
			if (a instanceof ColdValue.ObjectRef oa && b instanceof ColdValue.ObjectRef ob) {
				return eq == (oa.heapId() == ob.heapId());
			}
			return null;
		}
		IntDomain da = IntDomain.fromValue(a);
		IntDomain db = IntDomain.fromValue(b);
		boolean bitsConflict = ((da.knownOnes() & db.knownZeros()) | (da.knownZeros() & db.knownOnes())) != 0;
		return switch (opcode) {
			case Opcodes.IF_ICMPEQ -> {
				if (da.isConstant() && db.isConstant()) yield da.min() == db.min();
				if (da.max() < db.min() || da.min() > db.max() || bitsConflict) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IF_ICMPNE -> {
				if (da.isConstant() && db.isConstant()) yield da.min() != db.min();
				if (da.max() < db.min() || da.min() > db.max() || bitsConflict) yield Boolean.TRUE;
				yield null;
			}
			case Opcodes.IF_ICMPLT -> {
				if (da.max() < db.min()) yield Boolean.TRUE;
				if (da.min() >= db.max()) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IF_ICMPGE -> {
				if (da.min() >= db.max()) yield Boolean.TRUE;
				if (da.max() < db.min()) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IF_ICMPGT -> {
				if (da.min() > db.max()) yield Boolean.TRUE;
				if (da.max() <= db.min()) yield Boolean.FALSE;
				yield null;
			}
			case Opcodes.IF_ICMPLE -> {
				if (da.max() <= db.min()) yield Boolean.TRUE;
				if (da.min() > db.max()) yield Boolean.FALSE;
				yield null;
			}
			default -> null;
		};
	}

	static Set<LabelNode> targets(TableSwitchInsnNode ts, IntDomain d) {
		Set<LabelNode> feasible = new LinkedHashSet<>();
		for (int i = 0; i < ts.labels.size(); i++) {
			if (d.contains(ts.min + i)) {
				feasible.add(ts.labels.get(i));
			}
		}
		if (d.min() < ts.min || d.max() > ts.max) {
			feasible.add(ts.dflt);
		}
		if (feasible.isEmpty()) {
			feasible.add(ts.dflt);
		}
		return feasible;
	}

	static Set<LabelNode> targets(LookupSwitchInsnNode ls, IntDomain d) {
		Set<LabelNode> feasible = new LinkedHashSet<>();
		Set<Integer> matchedKeys = new HashSet<>();
		for (int i = 0; i < ls.keys.size(); i++) {
			int k = ls.keys.get(i);
			if (d.contains(k)) {
				feasible.add(ls.labels.get(i));
				matchedKeys.add(k);
			}
		}
		boolean defaultPossible = true;
		long span = (long) d.max() - d.min();
		if (span >= 0 && span <= 256) {
			defaultPossible = false;
			for (long v = d.min(); v <= d.max(); v++) {
				if (d.contains((int) v) && !matchedKeys.contains((int) v)) {
					defaultPossible = true;
					break;
				}
			}
		}
		if (defaultPossible || feasible.isEmpty()) {
			feasible.add(ls.dflt);
		}
		return feasible;
	}
}
