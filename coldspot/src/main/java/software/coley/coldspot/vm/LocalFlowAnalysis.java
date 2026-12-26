package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.IntDomain;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.value.LongDomain;
import software.coley.coldspot.value.ValueKind;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;
import static software.coley.coldspot.value.Provenance.EMPTY;
import static software.coley.coldspot.vm.JvmOperations.*;

/**
 * Heap-independent fixed point for methods too branchy to enumerate. ASM visits both conditional
 * edges and every protected handler. Only the final frames (never intermediate visits) are evidence.
 */
public record LocalFlowAnalysis(@Nonnull Map<JumpInsnNode, BranchOutcome> branches,
                                @Nonnull Map<AbstractInsnNode, Set<LabelNode>> switches,
                                @Nonnull Map<AbstractInsnNode, ColdValue> constants) {
	private static final LocalFlowAnalysis NONE = new LocalFlowAnalysis(Map.of(), Map.of(), Map.of());

	/** Bind instruction indices to nodes before any in-place rewriting can move them. */
	@Nonnull
	public static LocalFlowAnalysis fromExecution(@Nonnull String owner, @Nonnull MethodNode method,
	                                              @Nonnull ExecutionResult execution) {
		if (execution.truncatedByBudget()) return NONE;
		Map<JumpInsnNode, BranchOutcome> branches = new HashMap<>();
		Map<AbstractInsnNode, Set<LabelNode>> switches = new HashMap<>();
		Map<AbstractInsnNode, ColdValue> constants = new HashMap<>();
		int i = 0;
		for (AbstractInsnNode node : method.instructions) {
			int op = node.getOpcode();
			InstructionSite site = new InstructionSite(owner, method.name, method.desc, i++);
			if (node instanceof JumpInsnNode jump) {
				BranchOutcome outcome = execution.branchOutcomes().get(site);
				if (outcome != null) branches.put(jump, outcome);
			} else if (op == TABLESWITCH || op == LOOKUPSWITCH) {
				Set<LabelNode> targets = execution.switchTargets().get(site);
				if (targets != null) switches.put(node, targets);
			} else if ((op >= ILOAD && op <= DLOAD) || (op >= IADD && op <= LXOR) || (op >= I2L && op <= DCMPG)) {
				ColdValue value = execution.producedValues().get(site);
				if (value != null && value.isConcrete()) constants.put(node, value);
			}
		}
		return new LocalFlowAnalysis(branches, switches, constants);
	}

	@Nonnull
	public static LocalFlowAnalysis analyze(@Nonnull String owner, @Nonnull MethodNode method) {
		return analyze(owner, method, null);
	}

	@Nonnull
	public static LocalFlowAnalysis analyze(@Nonnull String owner, @Nonnull MethodNode method, @Nullable ColdSpotVm vm) {
		int size = method.instructions.size();
		if (size == 0 || (long) size * (method.maxStack + method.maxLocals + 1L) > 6_000_000L) return NONE;
		try {
			Transfers transfers = new Transfers(owner, vm);
			Analyzer<ColdValue> analyzer = new Analyzer<>(transfers);
			Frame<ColdValue>[] frames = analyzer.analyze(owner, method);
			Map<JumpInsnNode, BranchOutcome> branches = new HashMap<>();
			Map<AbstractInsnNode, Set<LabelNode>> switches = new HashMap<>();
			Map<AbstractInsnNode, ColdValue> constants = new HashMap<>();
			for (int i = 0; i < size; i++) {
				Frame<ColdValue> frame = frames[i];
				if (frame == null) continue;
				AbstractInsnNode insn = method.instructions.get(i);
				int op = insn.getOpcode();
				int top = frame.getStackSize() - 1;
				if (insn instanceof JumpInsnNode jump && op != JSR && op != GOTO) {
					Boolean taken = op >= IF_ICMPEQ && op <= IF_ACMPNE
							? evalBinaryJump(op, frame.getStack(top - 1), frame.getStack(top))
							: evalUnaryJump(op, frame.getStack(top));
					if (taken != null) branches.put(jump, taken ? BranchOutcome.ALWAYS_TAKEN : BranchOutcome.ALWAYS_FALLTHROUGH);
				} else if (insn instanceof TableSwitchInsnNode ts) {
					switches.put(ts, targets(ts, IntDomain.fromValue(frame.getStack(top))));
				} else if (insn instanceof LookupSwitchInsnNode ls) {
					switches.put(ls, targets(ls, IntDomain.fromValue(frame.getStack(top))));
				} else {
					ColdValue result;
					if (op == INVOKESTATIC && vm != null) {
						MethodInsnNode call = (MethodInsnNode) insn;
						int count = Type.getArgumentTypes(call.desc).length;
						ColdValue[] args = new ColdValue[count];
						for (int arg = 0; arg < count; arg++) args[arg] = frame.getStack(top + 1 - count + arg);
						result = transfers.naryOperation(insn, List.of(args));
						if (result == null) continue;
					} else if (op >= ILOAD && op <= DLOAD)
						result = frame.getLocal(((VarInsnNode) insn).var);
					else if ((op >= INEG && op <= DNEG) || (op >= I2L && op <= I2S))
						result = transfers.unaryOperation(insn, frame.getStack(top));
					else if ((op >= IADD && op <= DREM) || (op >= ISHL && op <= LXOR) || (op >= LCMP && op <= DCMPG))
						result = transfers.binaryOperation(insn, frame.getStack(top - 1), frame.getStack(top));
					else continue;
					if (result.isConcrete()) constants.put(insn, result);
				}
			}
			return new LocalFlowAnalysis(branches, switches, constants);
		} catch (AnalyzerException | IllegalArgumentException | IndexOutOfBoundsException | ExecutionLimit invalid) {
			return NONE;
		}
	}

	private static final class Transfers extends Interpreter<ColdValue> {
		private static final ColdValue TOP = new ColdValue.UnknownValue(ValueKind.RETURN_ADDRESS, null, EMPTY);
		private static final ColdValue NOT_NULL = new ColdValue.UnknownValue(ValueKind.REFERENCE, null, true, EMPTY);
		private static final ColdValue REF = new ColdValue.UnknownValue(ValueKind.REFERENCE, null, EMPTY);
		private static final ColdValue LONG_VALUE = new ColdValue.UnknownValue(ValueKind.LONG, null, EMPTY);
		private static final ColdValue INT = new ColdValue.UnknownValue(ValueKind.INT, null, EMPTY);

		private final String owner;
		private final ColdSpotVm vm;
		private final Map<Call, ColdValue> summaries = new HashMap<>();
		private int remaining = 32;

		private Transfers(String owner, ColdSpotVm vm) {
			super(ASM9);
			this.owner = owner;
			this.vm = vm;
		}

		private record Call(MethodInsnNode method, List<ColdValue> arguments) {}

		@Override
		public ColdValue newValue(Type type) {
			if (type == null) return TOP;
			if (type.getSort() == Type.VOID) return null;
			return ColdValue.unknown(type, EMPTY);
		}

		@Override
		public ColdValue newParameterValue(boolean instance, int local, Type type) {
			return instance && local == 0 ? NOT_NULL : newValue(type);
		}

		@Override
		public ColdValue newExceptionValue(TryCatchBlockNode block, Frame<ColdValue> frame, Type exceptionType) {
			return NOT_NULL;
		}

		@Override
		public ColdValue newOperation(AbstractInsnNode insn) {
			int op = insn.getOpcode();
			return switch (op) {
				case ACONST_NULL -> new ColdValue.NullRef(EMPTY);
				case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5 -> new ColdValue.ConcreteInt(op - ICONST_0, EMPTY);
				case LCONST_0, LCONST_1 -> new ColdValue.ConcreteLong(op - LCONST_0, EMPTY);
				case FCONST_0, FCONST_1, FCONST_2 -> new ColdValue.ConcreteFloat(op - FCONST_0, EMPTY);
				case DCONST_0, DCONST_1 -> new ColdValue.ConcreteDouble(op - DCONST_0, EMPTY);
				case BIPUSH, SIPUSH -> new ColdValue.ConcreteInt(((IntInsnNode) insn).operand, EMPTY);
				case LDC -> switch (((LdcInsnNode) insn).cst) {
					case Integer i -> new ColdValue.ConcreteInt(i, EMPTY);
					case Long l -> new ColdValue.ConcreteLong(l, EMPTY);
					case Float f -> new ColdValue.ConcreteFloat(f, EMPTY);
					case Double d -> new ColdValue.ConcreteDouble(d, EMPTY);
					case ConstantDynamic d -> newValue(Type.getType(d.getDescriptor()));
					default -> NOT_NULL;
				};
				case GETSTATIC -> field(insn);
				case NEW -> NOT_NULL;
				case JSR -> TOP;
				default -> throw ExecutionLimit.INSTANCE;
			};
		}

		private ColdValue field(AbstractInsnNode insn) {
			String desc = ((FieldInsnNode) insn).desc;
			return ColdValue.narrow(newValue(Type.getType(desc)), desc);
		}

		@Override
		public ColdValue copyOperation(AbstractInsnNode insn, ColdValue value) {
			return value;
		}

		@Override
		public ColdValue unaryOperation(AbstractInsnNode insn, ColdValue value) {
			int op = insn.getOpcode();
			if (op >= I2L && op <= I2S) return evalConversion(op, value, EMPTY);
			return switch (op) {
				case IINC -> ColdValue.ofIntDomain(IntDomain.fromValue(value).add(IntDomain.constant(((IincInsnNode) insn).incr)), EMPTY);
				case INEG -> ColdValue.ofIntDomain(IntDomain.fromValue(value).neg(), EMPTY);
				case LNEG -> ColdValue.ofLongDomain(LongDomain.fromValue(value).neg(), EMPTY);
				case FNEG -> value instanceof ColdValue.ConcreteFloat f ? new ColdValue.ConcreteFloat(-f.value(), EMPTY) : value;
				case DNEG -> value instanceof ColdValue.ConcreteDouble d ? new ColdValue.ConcreteDouble(-d.value(), EMPTY) : value;
				case GETFIELD -> field(insn);
				case NEWARRAY, ANEWARRAY -> NOT_NULL;
				case ARRAYLENGTH -> ColdValue.ofIntDomain(IntDomain.of(0, 0, 0, Integer.MAX_VALUE), EMPTY);
				case CHECKCAST -> value;
				case INSTANCEOF -> value instanceof ColdValue.NullRef ? new ColdValue.ConcreteInt(0, EMPTY)
						: ColdValue.ofIntDomain(IntDomain.of(0, 0, 0, 1), EMPTY);
				default -> null; // branch, return or store
			};
		}

		@Override
		public ColdValue binaryOperation(AbstractInsnNode insn, ColdValue a, ColdValue b) {
			int op = insn.getOpcode();
			return switch (op) {
				case IADD, ISUB, IMUL, IDIV, IREM, ISHL, ISHR, IUSHR, IAND, IOR, IXOR -> evalIntBinary(op, a, b, EMPTY);
				case LADD, LSUB, LMUL, LDIV, LREM, LSHL, LSHR, LUSHR, LAND, LOR, LXOR -> evalLongBinary(op, a, b, EMPTY);
				case FADD, FSUB, FMUL, FDIV, FREM -> evalFloatBinary(op, a, b, EMPTY);
				case DADD, DSUB, DMUL, DDIV, DREM -> evalDoubleBinary(op, a, b, EMPTY);
				case LCMP, FCMPL, FCMPG, DCMPL, DCMPG -> evalComparison(op, a, b, EMPTY);
				case IALOAD -> INT;
				case BALOAD -> ColdValue.narrow(INT, "B");
				case CALOAD -> ColdValue.narrow(INT, "C");
				case SALOAD -> ColdValue.narrow(INT, "S");
				case AALOAD -> REF;
				case LALOAD -> newValue(Type.LONG_TYPE);
				case FALOAD -> newValue(Type.FLOAT_TYPE);
				case DALOAD -> newValue(Type.DOUBLE_TYPE);
				default -> null;
			};
		}

		@Override
		public ColdValue ternaryOperation(AbstractInsnNode insn, ColdValue a, ColdValue b, ColdValue c) {
			return null;
		}

		@Override
		public ColdValue naryOperation(AbstractInsnNode insn, List<? extends ColdValue> args) {
			if (insn instanceof MultiANewArrayInsnNode) return NOT_NULL;
			String desc = insn instanceof MethodInsnNode call ? call.desc : ((InvokeDynamicInsnNode) insn).desc;
			Type ret = Type.getReturnType(desc);
			if (vm != null && insn.getOpcode() == INVOKESTATIC && ret.getSort() > Type.VOID && ret.getSort() < Type.ARRAY) {
				for (ColdValue argument : args) {
					if (argument.kind() == ValueKind.REFERENCE || argument == TOP) return newValue(ret);
				}
				MethodInsnNode method = (MethodInsnNode) insn;
				// A loop can discard one known bit of its induction variable on every visit.
				// Prove the general case once instead of spending the call budget on each bit.
				ColdValue[] widened = null;
				for (int i = 0; i < args.size(); i++) {
					ColdValue arg = args.get(i);
					if (arg instanceof ColdValue.AbstractInt || arg instanceof ColdValue.AbstractLong) {
						if (widened == null) widened = args.toArray(ColdValue[]::new);
						widened[i] = arg.kind() == ValueKind.INT ? INT : LONG_VALUE;
					}
				}
				Call key = new Call(method, widened == null ? List.copyOf(args) : List.of(widened));
				ColdValue cached = summaries.get(key);
				if (cached != null) return cached;
				if (remaining-- > 0) {
					ColdValue summary = vm.numericSummary(owner, method, key.arguments());
					ColdValue result = summary != null ? summary : newValue(ret);
					summaries.put(key, result);
					return result;
				}
			}
			return newValue(ret);
		}

		@Override
		public void returnOperation(AbstractInsnNode insn, ColdValue value, ColdValue expected) {}

		@Override
		public ColdValue merge(ColdValue a, ColdValue b) {
			if (a.equals(b)) return a;
			if (a.kind() != b.kind()) return TOP;
			// Widen moving endpoints immediately. Common bits still survive loops, e.g. an even induction variable.
			if (a.kind() == ValueKind.INT) {
				IntDomain x = IntDomain.fromValue(a), y = IntDomain.fromValue(b);
				return ColdValue.ofIntDomain(IntDomain.of(x.knownZeros() & y.knownZeros(), x.knownOnes() & y.knownOnes(),
						y.min() < x.min() ? Integer.MIN_VALUE : x.min(), y.max() > x.max() ? Integer.MAX_VALUE : x.max()), EMPTY);
			}
			if (a.kind() == ValueKind.LONG) {
				LongDomain x = LongDomain.fromValue(a), y = LongDomain.fromValue(b);
				return ColdValue.ofLongDomain(LongDomain.of(x.knownZeros() & y.knownZeros(), x.knownOnes() & y.knownOnes(),
						y.min() < x.min() ? Long.MIN_VALUE : x.min(), y.max() > x.max() ? Long.MAX_VALUE : x.max()), EMPTY);
			}
			return ColdValue.join(a, b);
		}
	}
}
