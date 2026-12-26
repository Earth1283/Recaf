package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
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
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import software.coley.coldspot.heap.ColdHeap;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.program.MethodKey;
import software.coley.coldspot.program.ObservedCallArgs;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.value.IntDomain;
import software.coley.coldspot.value.LongDomain;
import software.coley.coldspot.value.Provenance;
import software.coley.coldspot.value.ValueKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static software.coley.coldspot.vm.ClassHierarchy.findMethod;
import static software.coley.coldspot.vm.JvmOperations.*;

/**
 * Sandboxed partial-evaluating / abstract JVM bytecode interpreter.
 */
public final class ColdSpotVm {
	private static final int MAX_QUEUED_STATES = 64;
	private final ClassResolver resolver;
	private final ClassHierarchy hierarchy;
	private final ColdConfig config;
	private final boolean trackInstructions;
	private final boolean trackProvenance;

	public ColdSpotVm(@Nonnull ClassResolver resolver) {
		this(resolver, ColdConfig.DEFAULT);
	}

	public ColdSpotVm(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config) {
		this(resolver, config, true);
	}

	/**
	 * @param resolver
	 * 		Class lookup for interpreted instructions.
	 * @param config
	 * 		Execution limits and options.
	 * @param trackInstructions
	 * 		Whether to collect instruction-level results and value provenance. Whole-program call
	 * 		analysis only needs the heap, call edges, and observed arguments.
	 */
	public ColdSpotVm(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config, boolean trackInstructions) {
		this(resolver, config, trackInstructions, trackInstructions);
	}

	/** Collect instruction facts without allocating a provenance DAG for every intermediate value. */
	@Nonnull
	public static ColdSpotVm forOptimization(@Nonnull ClassResolver resolver, @Nonnull ColdConfig config) {
		return new ColdSpotVm(resolver, config, true, false);
	}

	private ColdSpotVm(ClassResolver resolver, ColdConfig config, boolean trackInstructions, boolean trackProvenance) {
		this.trackProvenance = trackProvenance;
		this.resolver = resolver;
		this.hierarchy = new ClassHierarchy(resolver);
		this.config = config;
		this.trackInstructions = trackInstructions;
	}

	@Nonnull
	private Provenance provenanceAt(@Nonnull InstructionSite site, Provenance... dependencies) {
		return trackProvenance ? Provenance.of(site, dependencies) : Provenance.EMPTY;
	}

	/**
	 * Executes a method with the supplied initial arguments.
	 */
	@Nonnull
	public ExecutionResult execute(
			@Nonnull String owner,
			@Nonnull String name,
			@Nonnull String desc,
			@Nonnull List<ColdValue> args
	) {
		ClassNode ownerNode = resolver.resolve(owner);
		if (ownerNode == null) {
			throw new IllegalArgumentException("Class not found: " + owner);
		}
		var resolved = hierarchy.resolveMethod(owner, name, desc);
		if (resolved == null) {
			throw new IllegalArgumentException("Method not found: " + owner + "." + name + desc);
		}
		return execute(resolved.owner(), resolved.method(), args);
	}

	/**
	 * Analyzes a method by supplying {@link ColdValue.UnknownValue} arguments matching its descriptor
	 * (plus an unknown {@code this} reference for instance methods).
	 */
	@Nonnull
	public ExecutionResult analyzeMethod(@Nonnull ClassNode owner, @Nonnull MethodNode method) {
		return analyzeMethod(owner, method, null, null);
	}

	/**
	 * Analyzes a method with optional whole-program specialized argument domains and
	 * effectively-final static field constants.
	 */
	@Nonnull
	public ExecutionResult analyzeMethod(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nullable ObservedCallArgs specializedArgs,
			@Nullable Map<FieldKey, Object> constantStaticFields
	) {
		ColdHeap initialHeap = constantStaticFields == null ? new ColdHeap() : ColdHeap.withStaticConstants(constantStaticFields);
		return analyzeMethodWithHeap(owner, method, specializedArgs, initialHeap);
	}

	/**
	 * Analyzes a method with optional specialized arguments, taking ownership of the supplied heap.
	 */
	@Nonnull
	public ExecutionResult analyzeMethodWithHeap(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nullable ObservedCallArgs specializedArgs,
			@Nonnull ColdHeap initialHeap
	) {
		int expectedArity = Type.getArgumentTypes(method.desc).length + ((method.access & Opcodes.ACC_STATIC) == 0 ? 1 : 0);
		List<ColdValue> args;
		if (specializedArgs != null && specializedArgs.size() == expectedArity) {
			args = specializedArgs.materializeIntoHeap(initialHeap);
		} else {
			args = new ArrayList<>(expectedArity);
			if ((method.access & Opcodes.ACC_STATIC) == 0) {
				args.add(new ColdValue.UnknownValue(ValueKind.REFERENCE, owner.name, true, Provenance.EMPTY));
			}
			for (Type argType : Type.getArgumentTypes(method.desc)) {
				args.add(ColdValue.unknown(argType, Provenance.EMPTY));
			}
		}
		return run(owner, method, args, initialHeap, true);
	}

	/**
	 * Executes a resolved {@link MethodNode} with explicit initial arguments.
	 */
	@Nonnull
	public ExecutionResult execute(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nonnull List<ColdValue> args
	) {
		return execute(owner, method, args, new ColdHeap());
	}

	/**
	 * Executes a resolved {@link MethodNode} with explicit initial arguments and pre-seeded heap.
	 */
	@Nonnull
	public ExecutionResult execute(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nonnull List<ColdValue> args,
			@Nonnull ColdHeap initialHeap
	) {
		return run(owner, method, args, initialHeap, false);
	}

	private ExecutionResult run(ClassNode owner, MethodNode method, List<ColdValue> args, ColdHeap initialHeap,
	                            boolean analysis) {
		ExecContext ctx = new ExecContext(analysis && !"<clinit>".equals(method.name));
		ColdHeap lastHeap = initialHeap;
		try {
			Frame root = createFrame(owner, method, args, initialHeap.currentAllocationMark());
			VmState initial = new VmState(initialHeap);
			initial.callStack.push(root);
			if ("<clinit>".equals(method.name)) {
				prepareClass(initialHeap, owner);
				initialHeap.markInitialized(owner.name);
			} else if (!analysis) {
				maybeTriggerClinit(initial, ctx, owner.name);
			}

			ctx.worklist.add(initial);
			while (!ctx.worklist.isEmpty() && !ctx.truncatedByBudget) {
				VmState state = ctx.worklist.poll();
				lastHeap = state.heap;
				runState(state, ctx, ctx.worklist);
			}
		} catch (ExecutionLimit | ColdHeap.AllocationLimit exhausted) {
			ctx.truncatedByBudget = true;
		}

		return new ExecutionResult(
				ctx.returnValue,
				ctx.completedHeap != null ? ctx.completedHeap : lastHeap,
				ctx.producedValues,
				ctx.producedStrings,
				ctx.branchOutcomes,
				ctx.switchTargets,
				ctx.reachedSites,
				ctx.impureCallSites,
				ctx.calledMethods,
				ctx.observedCallArgs,
				ctx.truncatedByBudget,
				ctx.stepsExecuted,
				ctx.completedHeap != null,
				ctx.exceptionalExit,
				ctx.externalEffects
		);
	}

	private void runState(
			@Nonnull VmState state,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		while (!state.callStack.isEmpty() && !ctx.truncatedByBudget) {
			if (ctx.stepsExecuted >= config.maxSteps()) {
				ctx.truncatedByBudget = true;
				return;
			}
			Frame frame = state.callStack.peek();
			InsnList insns = frame.method.instructions;
			if (frame.pc < 0 || frame.pc >= insns.size()) throw ExecutionLimit.INSTANCE;

			AbstractInsnNode insn = insns.get(frame.pc);
			int opcode = insn.getOpcode();
			if (opcode < 0) {
				// LabelNode, LineNumberNode, FrameNode
				frame.pc++;
				continue;
			}

			ctx.stepsExecuted++;
			InstructionSite site = frame.currentSite();
			if (trackInstructions) {
				ctx.reachedSites.add(site);
			}
			ctx.currentHeap = state.heap;

			switch (opcode) {
				case Opcodes.NOP -> frame.pc++;
				case Opcodes.ACONST_NULL -> {
					pushProduced(frame, ctx, site, new ColdValue.NullRef(provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.ICONST_M1, Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
						Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5 -> {
					int val = opcode - Opcodes.ICONST_0;
					pushProduced(frame, ctx, site, new ColdValue.ConcreteInt(val, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.LCONST_0, Opcodes.LCONST_1 -> {
					long val = opcode - Opcodes.LCONST_0;
					pushProduced(frame, ctx, site, new ColdValue.ConcreteLong(val, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 -> {
					float val = opcode - Opcodes.FCONST_0;
					pushProduced(frame, ctx, site, new ColdValue.ConcreteFloat(val, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.DCONST_0, Opcodes.DCONST_1 -> {
					double val = opcode - Opcodes.DCONST_0;
					pushProduced(frame, ctx, site, new ColdValue.ConcreteDouble(val, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.BIPUSH, Opcodes.SIPUSH -> {
					IntInsnNode ii = (IntInsnNode) insn;
					pushProduced(frame, ctx, site, new ColdValue.ConcreteInt(ii.operand, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.LDC -> {
					LdcInsnNode ldc = (LdcInsnNode) insn;
					ColdValue value = null;
					if (ldc.cst instanceof ConstantDynamic dynamic) {
						value = DynamicLinkage.constant(dynamic, state.heap, provenanceAt(site));
						if (value == null) unknownCall(state, frame, ctx, site);
					}
					pushProduced(frame, ctx, site, value != null ? value : valueFromLdc(ldc.cst, state.heap, site));
					frame.pc++;
				}
				case Opcodes.ILOAD, Opcodes.LLOAD, Opcodes.FLOAD, Opcodes.DLOAD, Opcodes.ALOAD -> {
					VarInsnNode vi = (VarInsnNode) insn;
					ColdValue val = getLocal(frame, vi.var, opcode);
					ColdValue loaded = val.withProvenance(provenanceAt(site, val.provenance()));
					pushProduced(frame, ctx, site, loaded, vi.var);
					frame.pc++;
				}
				case Opcodes.ISTORE, Opcodes.LSTORE, Opcodes.FSTORE, Opcodes.DSTORE, Opcodes.ASTORE -> {
					VarInsnNode vi = (VarInsnNode) insn;
					ColdValue val = frame.pop();
					frame.invalidateLocalOrigin(vi.var);
					ColdValue stored = val.withProvenance(provenanceAt(site, val.provenance()));
					setLocal(frame, vi.var, stored);
					frame.pc++;
				}
				case Opcodes.IINC -> {
					IincInsnNode iinc = (IincInsnNode) insn;
					ColdValue cur = getLocal(frame, iinc.var, Opcodes.ILOAD);
					frame.invalidateLocalOrigin(iinc.var);
					Provenance p = provenanceAt(site, cur.provenance());
					IntDomain nextDom = IntDomain.fromValue(cur).add(IntDomain.constant(iinc.incr));
					ColdValue next = ColdValue.ofIntDomain(nextDom, p);
					setLocal(frame, iinc.var, next);
					ctx.recordProduced(site, next);
					frame.pc++;
				}
				case Opcodes.POP, Opcodes.POP2 -> {
					frame.discard(opcode == Opcodes.POP ? 1 : 2);
					frame.pc++;
				}
				case Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2, Opcodes.DUP2, Opcodes.DUP2_X1, Opcodes.DUP2_X2 -> {
					int width = opcode >= Opcodes.DUP2 ? 2 : 1;
					int below = opcode - (width == 2 ? Opcodes.DUP2 : Opcodes.DUP);
					frame.duplicate(width, below);
					frame.pc++;
				}
				case Opcodes.SWAP -> {
					frame.swap();
					frame.pc++;
				}
				case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
						Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR -> {
					int aOrigin = frame.peekOrigin(1), bOrigin = frame.peekOrigin();
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					if ((opcode == Opcodes.IDIV || opcode == Opcodes.IREM) && IntDomain.fromValue(b).contains(0)
							&& fault(state, ctx, "java/lang/ArithmeticException", b instanceof ColdValue.ConcreteInt)) continue;
					if (aOrigin >= 0 && aOrigin == bOrigin && (opcode == Opcodes.IXOR || opcode == Opcodes.ISUB))
						pushProduced(frame, ctx, site, new ColdValue.ConcreteInt(0, provenanceAt(site, a.provenance(), b.provenance())));
					else
						pushProduced(frame, ctx, site, evalIntBinary(opcode, a, b, provenanceAt(site, a.provenance(), b.provenance())));
					frame.pc++;
				}
				case Opcodes.INEG -> {
					ColdValue a = frame.pop();
					Provenance p = provenanceAt(site, a.provenance());
					ColdValue res = ColdValue.ofIntDomain(IntDomain.fromValue(a).neg(), p);
					pushProduced(frame, ctx, site, res);
					frame.pc++;
				}
				case Opcodes.LADD, Opcodes.LSUB, Opcodes.LMUL, Opcodes.LDIV, Opcodes.LREM,
						Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND, Opcodes.LOR, Opcodes.LXOR -> {
					int aOrigin = frame.peekOrigin(1), bOrigin = frame.peekOrigin();
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					if (opcode == Opcodes.LDIV || opcode == Opcodes.LREM) {
						LongDomain d = LongDomain.fromValue(b);
						if (d.min() <= 0 && d.max() >= 0 && d.knownOnes() == 0 &&
								fault(state, ctx, "java/lang/ArithmeticException", d.isConstant())) continue;
					}
					if (aOrigin >= 0 && aOrigin == bOrigin && (opcode == Opcodes.LXOR || opcode == Opcodes.LSUB))
						pushProduced(frame, ctx, site, new ColdValue.ConcreteLong(0, provenanceAt(site, a.provenance(), b.provenance())));
					else
						pushProduced(frame, ctx, site, evalLongBinary(opcode, a, b, provenanceAt(site, a.provenance(), b.provenance())));
					frame.pc++;
				}
				case Opcodes.LNEG -> {
					ColdValue a = frame.pop();
					Provenance p = provenanceAt(site, a.provenance());
					ColdValue res = ColdValue.ofLongDomain(LongDomain.fromValue(a).neg(), p);
					pushProduced(frame, ctx, site, res);
					frame.pc++;
				}
				case Opcodes.FADD, Opcodes.FSUB, Opcodes.FMUL, Opcodes.FDIV, Opcodes.FREM -> {
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					pushProduced(frame, ctx, site, evalFloatBinary(opcode, a, b, provenanceAt(site, a.provenance(), b.provenance())));
					frame.pc++;
				}
				case Opcodes.FNEG -> {
					ColdValue a = frame.pop();
					Provenance p = provenanceAt(site, a.provenance());
					ColdValue res = a instanceof ColdValue.ConcreteFloat cf
							? new ColdValue.ConcreteFloat(-cf.value(), p)
							: new ColdValue.UnknownValue(ValueKind.FLOAT, null, p);
					pushProduced(frame, ctx, site, res);
					frame.pc++;
				}
				case Opcodes.DADD, Opcodes.DSUB, Opcodes.DMUL, Opcodes.DDIV, Opcodes.DREM -> {
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					pushProduced(frame, ctx, site, evalDoubleBinary(opcode, a, b, provenanceAt(site, a.provenance(), b.provenance())));
					frame.pc++;
				}
				case Opcodes.DNEG -> {
					ColdValue a = frame.pop();
					Provenance p = provenanceAt(site, a.provenance());
					ColdValue res = a instanceof ColdValue.ConcreteDouble cd
							? new ColdValue.ConcreteDouble(-cd.value(), p)
							: new ColdValue.UnknownValue(ValueKind.DOUBLE, null, p);
					pushProduced(frame, ctx, site, res);
					frame.pc++;
				}
				case Opcodes.I2L, Opcodes.I2F, Opcodes.I2D, Opcodes.L2I, Opcodes.L2F, Opcodes.L2D,
						Opcodes.F2I, Opcodes.F2L, Opcodes.F2D, Opcodes.D2I, Opcodes.D2L, Opcodes.D2F,
						Opcodes.I2B, Opcodes.I2C, Opcodes.I2S -> {
					ColdValue a = frame.pop();
					pushProduced(frame, ctx, site, evalConversion(opcode, a, provenanceAt(site, a.provenance())));
					frame.pc++;
				}
				case Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG -> {
					boolean same = frame.peekOrigin() >= 0 && frame.peekOrigin() == frame.peekOrigin(1);
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					Provenance p = provenanceAt(site, a.provenance(), b.provenance());
					pushProduced(frame, ctx, site, opcode == Opcodes.LCMP && same
							? new ColdValue.ConcreteInt(0, p) : evalComparison(opcode, a, b, p));
					frame.pc++;
				}
				case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFLT, Opcodes.IFGE, Opcodes.IFGT, Opcodes.IFLE,
						Opcodes.IFNULL, Opcodes.IFNONNULL -> {
					JumpInsnNode ji = (JumpInsnNode) insn;
					int aOrigin = frame.peekOrigin();
					ColdValue a = frame.pop();
					Boolean taken = evalUnaryJump(opcode, a);
					handleUnaryConditionalJump(state, frame, site, opcode, ji.label, a, aOrigin, taken, ctx, worklist);
				}
				case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE, Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE,
						Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE, Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> {
					JumpInsnNode ji = (JumpInsnNode) insn;
					int bOrigin = frame.peekOrigin();
					ColdValue b = frame.pop();
					int aOrigin = frame.peekOrigin();
					ColdValue a = frame.pop();
					Boolean taken = a == b || (aOrigin >= 0 && aOrigin == bOrigin)
							? Boolean.valueOf(opcode == Opcodes.IF_ICMPEQ || opcode == Opcodes.IF_ICMPGE ||
								opcode == Opcodes.IF_ICMPLE || opcode == Opcodes.IF_ACMPEQ)
							: evalBinaryJump(opcode, a, b);
					if (a instanceof ColdValue.ObjectRef left && b instanceof ColdValue.ObjectRef right &&
							left.heapId() != right.heapId() && mayAlias(state.heap, left, right)) taken = null;
					handleBinaryConditionalJump(state, frame, site, opcode, ji.label, a, aOrigin, b, bOrigin, taken, ctx, worklist);
				}
				case Opcodes.JSR -> {
					pushProduced(frame, ctx, site, new ColdValue.ReturnAddress(frame.pc + 1, provenanceAt(site)));
					frame.pc = frame.indexOf(((JumpInsnNode) insn).label);
				}
				case Opcodes.RET -> {
					int slot = ((VarInsnNode) insn).var;
					if (!(getLocal(frame, slot, opcode) instanceof ColdValue.ReturnAddress address)) throw ExecutionLimit.INSTANCE;
					frame.pc = address.pc();
				}
				case Opcodes.GOTO -> {
					JumpInsnNode ji = (JumpInsnNode) insn;
					frame.pc = frame.indexOf(ji.label);
				}
				case Opcodes.TABLESWITCH -> {
					TableSwitchInsnNode ts = (TableSwitchInsnNode) insn;
					int origin = frame.peekOrigin();
					ColdValue key = frame.pop();
					if (key instanceof ColdValue.ConcreteInt ci) {
						int idx = ci.value() - ts.min;
						LabelNode target = (idx >= 0 && idx < ts.labels.size()) ? ts.labels.get(idx) : ts.dflt;
						ctx.recordSwitchTarget(site, target);
						frame.pc = frame.indexOf(target);
					} else {
						dispatchSwitchTargets(state, frame, site, origin, key, targets(ts, IntDomain.fromValue(key)), ctx);
					}
				}
				case Opcodes.LOOKUPSWITCH -> {
					LookupSwitchInsnNode ls = (LookupSwitchInsnNode) insn;
					int origin = frame.peekOrigin();
					ColdValue key = frame.pop();
					if (key instanceof ColdValue.ConcreteInt ci) {
						LabelNode target = ls.dflt;
						for (int i = 0; i < ls.keys.size(); i++) {
							if (ls.keys.get(i) == ci.value()) {
								target = ls.labels.get(i);
								break;
							}
						}
						ctx.recordSwitchTarget(site, target);
						frame.pc = frame.indexOf(target);
					} else {
						dispatchSwitchTargets(state, frame, site, origin, key, targets(ls, IntDomain.fromValue(key)), ctx);
					}
				}
				case Opcodes.NEWARRAY, Opcodes.ANEWARRAY, Opcodes.MULTIANEWARRAY -> {
					String desc;
					int dims = 1;
					if (insn instanceof MultiANewArrayInsnNode multi) {
						desc = multi.desc;
						dims = multi.dims;
						if (dims < 1 || dims > 255 || dims > Type.getType(desc).getDimensions()) throw ExecutionLimit.INSTANCE;
					} else if (insn instanceof TypeInsnNode array) {
						desc = array.desc.startsWith("[") ? "[" + array.desc : "[L" + array.desc + ";";
					} else {
						desc = "[" + primitiveArrayElementDesc(((IntInsnNode) insn).operand);
					}
					int[] counts = new int[dims];
					Provenance[] deps = new Provenance[dims];
					boolean negative = false;
					boolean maybeNegative = false;
					for (int i = dims - 1; i >= 0; i--) {
						ColdValue count = frame.pop();
						deps[i] = count.provenance();
						IntDomain range = IntDomain.fromValue(count);
						negative |= range.max() < 0;
						maybeNegative |= range.min() < 0;
						counts[i] = range.isConstant() ? range.min() : -1;
					}
					if (maybeNegative && fault(state, ctx, "java/lang/NegativeArraySizeException", negative)) continue;
					pushProduced(frame, ctx, site, allocateArray(state.heap, desc, counts, 0, provenanceAt(site, deps)));
					frame.pc++;
				}
				case Opcodes.ARRAYLENGTH -> {
					ColdValue value = frame.pop();
					if (nullFault(state, ctx, value)) continue;
					Provenance p = provenanceAt(site, value.provenance());
					if (value instanceof ColdValue.ObjectRef ref && state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray array)
						pushProduced(frame, ctx, site, new ColdValue.ConcreteInt(array.length(), p));
					else
						pushProduced(frame, ctx, site, ColdValue.ofIntDomain(IntDomain.of(0, 0, 0, Integer.MAX_VALUE), p));
					frame.pc++;
				}
				case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD,
						Opcodes.AALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD,
						Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
						Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> {
					boolean store = opcode >= Opcodes.IASTORE;
					ColdValue value = store ? frame.pop() : null;
					ColdValue index = frame.pop();
					ColdValue reference = frame.pop();
					if (nullFault(state, ctx, reference)) continue;
					HeapObject.HeapArray array = reference instanceof ColdValue.ObjectRef ref &&
							state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray a ? a : null;
					IntDomain range = IntDomain.fromValue(index);
					if (array == null || range.min() < 0 || range.max() >= array.length()) {
						boolean invalid = range.max() < 0 || (array != null && (range.min() >= array.length() || array.length() == 0));
						if (fault(state, ctx, "java/lang/ArrayIndexOutOfBoundsException", invalid)) continue;
					}
					if (store) {
						if (opcode == Opcodes.AASTORE && !(value instanceof ColdValue.NullRef)) {
							Boolean allowed = array == null ? null : assignable(value, Type.getType(array.elementType()).getInternalName());
							if (!Boolean.TRUE.equals(allowed) &&
									fault(state, ctx, "java/lang/ArrayStoreException", Boolean.FALSE.equals(allowed))) continue;
						}
						if (array == null || array.id() < frame.heapWaterMark) frame.hasSideEffects = true;
						if (array == null) {
							state.heap.invalidateMutableState();
						} else {
							Provenance p = provenanceAt(site, reference.provenance(), index.provenance(), value.provenance());
							ColdValue stored = ColdValue.narrow(value, array.elementType()).withProvenance(p);
							if (range.isConstant()) {
								array.elements()[range.min()] = stored;
							} else {
								// A store through an unknown index invalidates every element it could alias.
								int lo = Math.max(0, range.min());
								int hi = Math.min(array.length() - 1, range.max());
								state.heap.charge(hi - lo + 1);
								for (int i = lo; i <= hi; i++) {
									if (range.contains(i)) array.elements()[i] = ColdValue.join(array.elements()[i], stored);
								}
							}
						}
					} else {
						Provenance p = provenanceAt(site, reference.provenance(), index.provenance());
						ColdValue loaded;
						if (array != null && range.isConstant()) {
							ColdValue element = array.elements()[range.min()];
							loaded = element.withProvenance(Provenance.merge(p, element.provenance()));
						} else if (array != null) {
							loaded = ColdValue.narrow(ColdValue.unknown(Type.getType(array.elementType()), p), array.elementType());
						} else {
							loaded = new ColdValue.UnknownValue(arrayLoadKind(opcode), null, p);
							if (opcode == Opcodes.CALOAD) loaded = ColdValue.narrow(loaded, "C");
							if (opcode == Opcodes.BALOAD) loaded = ColdValue.narrow(loaded, "B");
							if (opcode == Opcodes.SALOAD) loaded = ColdValue.narrow(loaded, "S");
						}
						pushProduced(frame, ctx, site, loaded);
					}
					frame.pc++;
				}
				case Opcodes.GETSTATIC -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
					if ("java/lang/Boolean".equals(fi.owner) && ("TRUE".equals(fi.name) || "FALSE".equals(fi.name))
							&& "Ljava/lang/Boolean;".equals(fi.desc)) {
						Provenance p = provenanceAt(site);
						pushProduced(frame, ctx, site, state.heap.box(fi.owner, "Z",
								new ColdValue.ConcreteInt("TRUE".equals(fi.name) ? 1 : 0, p), p));
						frame.pc++;
						continue;
					}
					if ("TYPE".equals(fi.name) && "Ljava/lang/Class;".equals(fi.desc)) {
						Type primitive = switch (fi.owner) {
							case "java/lang/Boolean" -> Type.BOOLEAN_TYPE;
							case "java/lang/Byte" -> Type.BYTE_TYPE;
							case "java/lang/Short" -> Type.SHORT_TYPE;
							case "java/lang/Character" -> Type.CHAR_TYPE;
							case "java/lang/Integer" -> Type.INT_TYPE;
							case "java/lang/Long" -> Type.LONG_TYPE;
							case "java/lang/Float" -> Type.FLOAT_TYPE;
							case "java/lang/Double" -> Type.DOUBLE_TYPE;
							case "java/lang/Void" -> Type.VOID_TYPE;
							default -> null;
						};
						if (primitive != null) {
							pushProduced(frame, ctx, site, new ColdValue.ObjectRef(state.heap.classToken(primitive).id(),
									"java/lang/Class", provenanceAt(site)));
							frame.pc++;
							continue;
						}
					}
					if ("java/nio/charset/StandardCharsets".equals(fi.owner)
							&& "Ljava/nio/charset/Charset;".equals(fi.desc)) {
						String charsetName = switch (fi.name) {
							case "UTF_8" -> "UTF-8";
							case "ISO_8859_1" -> "ISO-8859-1";
							case "US_ASCII" -> "US-ASCII";
							case "UTF_16" -> "UTF-16";
							case "UTF_16BE" -> "UTF-16BE";
							case "UTF_16LE" -> "UTF-16LE";
							default -> null;
						};
						if (charsetName != null) {
							HeapObject.HeapInstance cs = state.heap.newInstance("java/nio/charset/Charset");
							HeapObject.HeapString nameStr = state.heap.newString(charsetName);
							Provenance p = provenanceAt(site);
							cs.putField("name", "Ljava/lang/String;", new ColdValue.ObjectRef(nameStr.id(), "java/lang/String", p));
							pushProduced(frame, ctx, site, new ColdValue.ObjectRef(cs.id(), "java/nio/charset/Charset", p));
							frame.pc++;
							continue;
						}
					}
					ClassHierarchy.ResolvedField resolved = hierarchy.resolveField(fi.owner, fi.name, fi.desc);
					String declaring = resolved == null ? fi.owner : resolved.owner().name;
					FieldKey key = new FieldKey(declaring, fi.name, fi.desc);
					if (resolved != null && (resolved.field().access & Opcodes.ACC_VOLATILE) != 0) {
						frame.hasSideEffects = true;
						ctx.externalEffects = true;
					}
					if (!ctx.analysis && maybeTriggerClinit(state, ctx, declaring)) continue;
					if (ctx.analysis && !state.heap.hasConstant(key)) possibleInitialization(state, frame, ctx, declaring);
					ColdValue val;
					if (state.heap.hasStaticField(key)) {
						val = state.heap.getStaticField(key);
					} else if (resolved != null && (resolved.field().access & Opcodes.ACC_FINAL) != 0
							&& resolved.field().value != null) {
						val = ColdValue.narrow(valueFromLdc(resolved.field().value, state.heap, site), fi.desc);
					} else if (resolved != null && !ctx.analysis && state.heap.isInitialized(declaring)) {
						val = ColdHeap.defaultValueForDesc(fi.desc);
					} else {
						// Unresolved external fields and mutable statics at an arbitrary entry have no known value.
						val = ColdValue.narrow(ColdValue.unknown(Type.getType(fi.desc), Provenance.EMPTY), fi.desc);
					}
					if (ctx.analysis && !declaring.equals(frame.owner.name) && !state.heap.hasConstant(key))
						frame.hasSideEffects = true;
					ColdValue loaded = val.withProvenance(provenanceAt(site, val.provenance()));
					pushProduced(frame, ctx, site, loaded);
					frame.pc++;
				}
				case Opcodes.PUTSTATIC -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
					ClassHierarchy.ResolvedField resolved = hierarchy.resolveField(fi.owner, fi.name, fi.desc);
					String declaring = resolved == null ? fi.owner : resolved.owner().name;
					if (!ctx.analysis && maybeTriggerClinit(state, ctx, declaring)) continue;
					if (ctx.analysis) possibleInitialization(state, frame, ctx, declaring);
					frame.hasSideEffects = true;
					if (!"<clinit>".equals(frame.method.name) || !declaring.equals(frame.owner.name)) ctx.externalEffects = true;
					ColdValue val = frame.pop();
					state.heap.putStaticField(new FieldKey(declaring, fi.name, fi.desc),
							val.withProvenance(provenanceAt(site, val.provenance())));
					frame.pc++;
				}
				case Opcodes.GETFIELD, Opcodes.PUTFIELD -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
					ColdValue val = opcode == Opcodes.PUTFIELD ? frame.pop() : null;
					ColdValue obj = frame.pop();
					if (nullFault(state, ctx, obj)) continue;
					ClassHierarchy.ResolvedField resolved = hierarchy.resolveField(fi.owner, fi.name, fi.desc);
					String declaring = resolved == null ? fi.owner : resolved.owner().name;
					HeapObject.HeapInstance instance = obj instanceof ColdValue.ObjectRef ref &&
							state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance inst ? inst : null;
					if (resolved == null || (resolved.field().access & Opcodes.ACC_VOLATILE) != 0) frame.hasSideEffects = true;
					if (opcode == Opcodes.PUTFIELD) {
						if (instance == null || instance.id() < frame.heapWaterMark) frame.hasSideEffects = true;
						if (instance != null)
							instance.putField(declaring, fi.name, fi.desc, val.withProvenance(provenanceAt(site, obj.provenance(), val.provenance())));
						else
							state.heap.invalidateMutableState();
					} else {
						Provenance p = provenanceAt(site, obj.provenance());
						if (instance != null && resolved != null) {
							ColdValue field = instance.getField(declaring, fi.name, fi.desc);
							pushProduced(frame, ctx, site, field.withProvenance(Provenance.merge(p, field.provenance())));
						} else {
							pushProduced(frame, ctx, site, ColdValue.narrow(ColdValue.unknown(Type.getType(fi.desc), p), fi.desc));
						}
					}
					frame.pc++;
				}
				case Opcodes.NEW -> {
					TypeInsnNode ti = (TypeInsnNode) insn;
					if (!ctx.analysis && maybeTriggerClinit(state, ctx, ti.desc)) continue;
					if (ctx.analysis) possibleInitialization(state, frame, ctx, ti.desc);
					HeapObject.HeapInstance inst = state.heap.newInstance(ti.desc);
					pushProduced(frame, ctx, site, new ColdValue.ObjectRef(inst.id(), ti.desc, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.CHECKCAST, Opcodes.INSTANCEOF -> {
					TypeInsnNode ti = (TypeInsnNode) insn;
					int origin = frame.peekOrigin();
					ColdValue val = frame.pop();
					Provenance p = provenanceAt(site, val.provenance());
					Boolean matches = assignable(val, ti.desc);
					if (opcode == Opcodes.CHECKCAST) {
						if (!(val instanceof ColdValue.NullRef) && !Boolean.TRUE.equals(matches)
								&& fault(state, ctx, "java/lang/ClassCastException", Boolean.FALSE.equals(matches))) continue;
						ColdValue cast = val instanceof ColdValue.UnknownValue u && matches == null
								? new ColdValue.UnknownValue(ValueKind.REFERENCE, ti.desc, u.nonNull(), p) : val.withProvenance(p);
						pushProduced(frame, ctx, site, cast, origin);
					} else {
						if (val instanceof ColdValue.NullRef) matches = false;
						if (Boolean.TRUE.equals(matches) && !ColdValue.isGuaranteedNonNull(val)) matches = null;
						pushProduced(frame, ctx, site, matches == null
								? ColdValue.ofIntDomain(IntDomain.of(0, 0, 0, 1), p)
								: new ColdValue.ConcreteInt(matches ? 1 : 0, p));
					}
					frame.pc++;
				}
				case Opcodes.INVOKESTATIC, Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE -> {
					MethodInsnNode mi = (MethodInsnNode) insn;
					if (opcode == Opcodes.INVOKESTATIC) {
						ClassHierarchy.ResolvedMethod target = hierarchy.resolveMethod(mi.owner, mi.name, mi.desc);
						String declaring = target == null ? mi.owner : target.owner().name;
						if (!ctx.analysis && maybeTriggerClinit(state, ctx, declaring)) continue;
						if (ctx.analysis) possibleInitialization(state, frame, ctx, declaring);
					}
					handleInvoke(state, frame, mi, site, ctx);
				}
				case Opcodes.INVOKEDYNAMIC -> {
					InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) insn;
					Type[] argTypes = Type.getArgumentTypes(indy.desc);
					ColdValue[] args = new ColdValue[argTypes.length];
					Provenance[] deps = new Provenance[argTypes.length];
					for (int i = argTypes.length - 1; i >= 0; i--) {
						args[i] = frame.pop();
						deps[i] = args[i].provenance();
					}
					Provenance p = provenanceAt(site, deps);
					ColdValue result = DynamicLinkage.invoke(indy, argTypes, Arrays.asList(args), state.heap, p);
					if (result == null) {
						unknownCall(state, frame, ctx, site);
						Type ret = Type.getReturnType(indy.desc);
						if (ret.getSort() != Type.VOID) result = ColdValue.unknown(ret, p);
					}
					if (result != null) pushProduced(frame, ctx, site, result);
					frame.pc++;
				}
				case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN -> {
					ColdValue ret = ColdValue.narrow(frame.pop(), Type.getReturnType(frame.method.desc).getDescriptor());
					ColdValue withSite = ret.withProvenance(provenanceAt(site, ret.provenance()));
					boolean calleeHadSideEffects = frame.hasSideEffects;
					state.callStack.pop();
					if (state.callStack.isEmpty()) {
						ctx.externalEffects |= calleeHadSideEffects;
						ctx.complete(state.heap, withSite);
					} else {
						Frame caller = state.callStack.peek();
						InstructionSite callerSite = caller.currentSite();
						if (calleeHadSideEffects) {
							caller.hasSideEffects = true;
							ctx.recordImpureCall(callerSite);
						}
						ColdValue callerVal = withSite.withProvenance(provenanceAt(callerSite, withSite.provenance()));
						pushProduced(caller, ctx, callerSite, callerVal);
						caller.pc++;
					}
				}
				case Opcodes.RETURN -> {
					boolean wasImplicitClinit = state.implicitClinitFrames.remove(frame);
					boolean calleeHadSideEffects = frame.hasSideEffects;
					state.callStack.pop();
					if (state.callStack.isEmpty()) {
						if (!frame.method.name.equals("<clinit>")) ctx.externalEffects |= calleeHadSideEffects;
						ctx.complete(state.heap, null);
					} else if (!wasImplicitClinit) {
						Frame caller = state.callStack.peek();
						if (calleeHadSideEffects) {
							caller.hasSideEffects = true;
							ctx.recordImpureCall(caller.currentSite());
						}
						caller.pc++;
					}
				}
				case Opcodes.ATHROW -> {
					ColdValue exception = frame.pop();
					if (!nullFault(state, ctx, exception)) {
						String exact = exception instanceof ColdValue.ObjectRef ref ? ref.internalType() : null;
						dispatchException(state, ctx, exception, exact, true);
					}
				}
				case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> {
					ColdValue obj = frame.pop();
					frame.hasSideEffects = true;
					ctx.externalEffects = true;
					if (nullFault(state, ctx, obj)) continue;
					if (obj instanceof ColdValue.ObjectRef ref) {
						int count = state.monitors.getOrDefault(ref.heapId(), 0);
						if (opcode == Opcodes.MONITOREXIT && count == 0 &&
								fault(state, ctx, "java/lang/IllegalMonitorStateException", true)) continue;
						state.monitors.put(ref.heapId(), count + (opcode == Opcodes.MONITORENTER ? 1 : -1));
					} else if (opcode == Opcodes.MONITOREXIT) {
						fault(state, ctx, "java/lang/IllegalMonitorStateException", false);
					}
					frame.pc++;
				}
				default -> throw ExecutionLimit.INSTANCE;
			}
		}
	}

	// Distinct virtual allocations need not be distinct JVM references for factories, interned strings,
	// cached wrappers, or values materialized from separately summarized arguments.
	private static boolean mayAlias(ColdHeap heap, ColdValue.ObjectRef a, ColdValue.ObjectRef b) {
		if (!a.internalType().equals(b.internalType())) return false;
		if (heap.getObject(a.heapId()) instanceof HeapObject.HeapLambda) return true;
		return switch (a.internalType()) {
			case "java/lang/String" -> !(heap.getObject(a.heapId()) instanceof HeapObject.HeapString x &&
					heap.getObject(b.heapId()) instanceof HeapObject.HeapString y && !x.value().equals(y.value()));
			case "java/lang/Integer", "java/lang/Long", "java/lang/Boolean", "java/lang/Character", "java/lang/Byte",
					"java/lang/Short", "java/lang/Float", "java/lang/Double", "java/nio/charset/Charset",
					"java/util/Base64$Decoder", "java/lang/invoke/MethodHandle" -> true;
			default -> false;
		};
	}

	private void handleInvoke(
			@Nonnull VmState state,
			@Nonnull Frame frame,
			@Nonnull MethodInsnNode mi,
			@Nonnull InstructionSite site,
			@Nonnull ExecContext ctx
	) {
		Type[] argTypes = Type.getArgumentTypes(mi.desc);
		List<ColdValue> args = new ArrayList<>(argTypes.length);
		for (int i = 0; i < argTypes.length; i++) {
			args.add(null);
		}
		for (int i = argTypes.length - 1; i >= 0; i--) {
			args.set(i, frame.pop());
		}
		ColdValue receiver = mi.getOpcode() == Opcodes.INVOKESTATIC ? null : frame.pop();

		if (receiver instanceof ColdValue.ObjectRef ref) {
			DynamicLinkage.DirectCall direct = DynamicLinkage.directCall(state.heap.getObject(ref.heapId()), mi, args);
			if (direct != null) {
				if (direct.method().getOpcode() == Opcodes.INVOKESTATIC) {
					if (!ctx.analysis && maybeTriggerClinit(state, ctx, direct.method().owner)) {
						// Replay the original instruction after class initialization.
						frame.push(receiver);
						args.forEach(frame::push);
						return;
					}
					if (ctx.analysis) possibleInitialization(state, frame, ctx, direct.method().owner);
				}
				mi = direct.method();
				receiver = direct.receiver();
				args = direct.args();
			}
		}
		if (receiver != null && nullFault(state, ctx, receiver)) return;
		int depCount = args.size() + (receiver != null ? 1 : 0);
		Provenance[] deps = new Provenance[depCount];
		int d = 0;
		if (receiver != null) {
			deps[d++] = receiver.provenance();
		}
		for (ColdValue arg : args) {
			deps[d++] = arg.provenance();
		}
		Provenance callProv = provenanceAt(site, deps);

		Optional<JdkShims.ShimResult> shim = JdkShims.tryInvoke(
				mi.owner, mi.name, mi.desc, receiver, args, state.heap, frame.heapWaterMark, hierarchy, callProv);
		if (shim.isPresent()) {
			if (shim.get().value() instanceof ColdValue.UnknownValue)
				dispatchException(state, ctx, null, null, false);
			if (shim.get().mutatedExternalHeap()) {
				frame.hasSideEffects = true;
				ctx.recordImpureCall(site);
			}
			if (shim.get().exceptionType() != null) {
				fault(state, ctx, shim.get().exceptionType(), true);
				return;
			}
			ColdValue ret = shim.get().value();
			if (ret != null) {
				pushProduced(frame, ctx, site, ret);
			}
			frame.pc++;
			return;
		}

		// Resolve target method in class hierarchy
		String lookupOwner = mi.owner;
		boolean virtual = mi.getOpcode() == Opcodes.INVOKEVIRTUAL || mi.getOpcode() == Opcodes.INVOKEINTERFACE;
		if (virtual && receiver instanceof ColdValue.ObjectRef ref) {
			lookupOwner = ref.internalType();
		}
		ClassHierarchy.ResolvedMethod resolved = hierarchy.resolveMethod(lookupOwner, mi.name, mi.desc);
		// Unknown receivers may dispatch to an overriding implementation in another JAR.
		if (resolved != null && virtual && !(receiver instanceof ColdValue.ObjectRef) &&
				(resolved.method().access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) == 0 &&
				(resolved.owner().access & Opcodes.ACC_FINAL) == 0) resolved = null;

		if (resolved != null && resolved.method().instructions.size() > 0) {
			List<ColdValue> calleeArgs = new ArrayList<>(args.size() + 1);
			if (receiver != null) {
				calleeArgs.add(receiver);
			}
			calleeArgs.addAll(args);
			MethodKey targetKey = new MethodKey(resolved.owner().name, resolved.method().name, resolved.method().desc);
			ctx.calledMethods.add(targetKey);
			ctx.recordCallArgs(targetKey, ObservedCallArgs.fromCallSite(calleeArgs, state.heap));

			if (state.callStack.size() >= config.maxCallDepth()) {
				ctx.truncatedByBudget = true;
				frame.hasSideEffects = true;
				ctx.recordImpureCall(site);
			} else {
				Frame callee = createFrame(resolved.owner(), resolved.method(), calleeArgs, state.heap.currentAllocationMark());
				state.callStack.push(callee);
				return;
			}
		} else {
			if (resolved != null) {
				ctx.calledMethods.add(new MethodKey(resolved.owner().name, resolved.method().name, resolved.method().desc));
			} else if (!mi.owner.startsWith("java/") && !mi.owner.startsWith("javax/")
					&& !mi.owner.startsWith("sun/") && !mi.owner.startsWith("jdk/")) {
				ctx.calledMethods.add(new MethodKey(mi.owner, mi.name, mi.desc));
			}
			unknownCall(state, frame, ctx, site);
		}

		// External or unresolvable call: push UnknownValue of return type
		Type retType = Type.getReturnType(mi.desc);
		if (retType.getSort() != Type.VOID) {
			pushProduced(frame, ctx, site, ColdValue.unknown(retType, callProv));
		}
		frame.pc++;
	}

	private void unknownCall(VmState state, Frame frame, ExecContext ctx, InstructionSite site) {
		frame.hasSideEffects = true;
		ctx.recordImpureCall(site);
		ctx.externalEffects = true;
		state.heap.invalidateMutableState();
		dispatchException(state, ctx, null, null, false);
	}

	/** Bounded, independent numeric summaries for the fixed-point interpreter. */
	@Nullable
	ColdValue numericSummary(String caller, MethodInsnNode call, List<ColdValue> args) {
		if (call.owner.startsWith("java/")) {
			var shim = JdkShims.tryInvoke(call.owner, call.name, call.desc, null, args, new ColdHeap(), 1, hierarchy, Provenance.EMPTY);
			if (shim.isEmpty() || shim.get().mutatedExternalHeap() || shim.get().exceptionType() != null) return null;
			return shim.get().value();
		}
		var target = hierarchy.resolveMethod(call.owner, call.name, call.desc);
		if (target == null || mayInitialize(caller, target.owner().name)) return null;
		MethodNode method = target.method();
		if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_NATIVE)) != Opcodes.ACC_STATIC ||
				method.instructions.size() > 128 || !method.tryCatchBlocks.isEmpty()) return null;
		// No reads from the caller's heap and no arbitrary interprocedural recursion in this fallback.
		for (AbstractInsnNode insn : method.instructions) {
			if (insn instanceof LdcInsnNode ldc && !(ldc.cst instanceof Number)) return null;
			if (insn.getOpcode() >= Opcodes.GETSTATIC &&
					!(insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC && mi.owner.startsWith("java/lang/")))
				return null;
		}
		ColdConfig limits = new ColdConfig(Math.min(config.maxSteps(), 256), Math.min(config.maxCallDepth(), 4),
				Math.min(config.maxBranchVisits(), 16), false);
		var result = new ColdSpotVm(resolver, limits, false).run(target.owner(), method, args, new ColdHeap(), true);
		return result.truncatedByBudget() || result.externalEffects() || result.exceptionalExit() ? null : result.returnValue();
	}

	// At an arbitrary method entry an external class may or may not have been initialized.
	// Include paths through an enclosing handler before drawing conclusions at a later join.
	private void possibleInitialization(VmState state, Frame frame, ExecContext ctx, String owner) {
		if (state.heap.isInitialized(owner) || !mayInitialize(frame.owner.name, owner)) return;
		frame.hasSideEffects = true;
		state.heap.invalidateMutableState();
		dispatchException(state, ctx, null, null, false);
		state.heap.markInitialized(owner);
	}

	private boolean mayInitialize(String caller, String owner) {
		if (owner.equals(caller) || owner.startsWith("java/")) return false;
		ClassNode node = resolver.resolve(owner);
		if (node == null) return true;
		if ((node.superName != null && !"java/lang/Object".equals(node.superName)) || !node.interfaces.isEmpty()) return true;
		MethodNode init = findMethod(node, "<clinit>", "()V");
		if (init == null) return false;
		// Initializers consisting only of literal assignments to their own fields have no external effects.
		for (AbstractInsnNode insn : init.instructions) {
			int op = insn.getOpcode();
			if (op < 0 || op <= Opcodes.SIPUSH || op == Opcodes.RETURN) continue;
			if (insn instanceof LdcInsnNode ldc && (ldc.cst instanceof Number || ldc.cst instanceof String)) continue;
			if (op == Opcodes.PUTSTATIC && ((FieldInsnNode) insn).owner.equals(owner)) continue;
			return true;
		}
		return false;
	}

	private static void prepareClass(ColdHeap heap, ClassNode owner) {
		for (FieldNode field : owner.fields) {
			if ((field.access & Opcodes.ACC_STATIC) == 0 || field.value == null) continue;
			FieldKey key = new FieldKey(owner.name, field.name, field.desc);
			if (heap.hasStaticField(key)) continue;
			ColdValue value = switch (field.value) {
				case Integer i -> new ColdValue.ConcreteInt(i, Provenance.EMPTY);
				case Long l -> new ColdValue.ConcreteLong(l, Provenance.EMPTY);
				case Float f -> new ColdValue.ConcreteFloat(f, Provenance.EMPTY);
				case Double d -> new ColdValue.ConcreteDouble(d, Provenance.EMPTY);
				case String s -> new ColdValue.ObjectRef(heap.internString(s).id(), "java/lang/String", Provenance.EMPTY);
				default -> throw ExecutionLimit.INSTANCE;
			};
			heap.putStaticField(key, value);
		}
	}

	private boolean maybeTriggerClinit(VmState state, ExecContext ctx, String owner) {
		if (!config.autoRunClinit()) return false;
		if (state.heap.isErroneous(owner)) return fault(state, ctx, "java/lang/NoClassDefFoundError", true);
		if (state.heap.isInitialized(owner)) return false;
		int size = state.callStack.size();
		ClassNode node = resolver.resolve(owner);
		// Frames are pushed in reverse execution order: superclass, interfaces declaring defaults, then class.
		while (node != null && !state.heap.isInitialized(node.name)) {
			pushInitializer(state, node);
			if ((node.access & Opcodes.ACC_INTERFACE) != 0) break;
			if (!node.interfaces.isEmpty()) {
				List<ClassNode> defaults = new ArrayList<>();
				collectDefaultInterfaces(node, new HashSet<>(), defaults, 0);
				for (int i = defaults.size() - 1; i >= 0; i--) {
					ClassNode itf = defaults.get(i);
					if (!state.heap.isInitialized(itf.name)) pushInitializer(state, itf);
				}
			}
			node = node.superName == null ? null : resolver.resolve(node.superName);
		}
		return state.callStack.size() != size;
	}

	private void pushInitializer(VmState state, ClassNode node) {
		state.heap.markInitialized(node.name);
		prepareClass(state.heap, node);
		MethodNode init = findMethod(node, "<clinit>", "()V");
		if (init == null || init.instructions.size() == 0) return;
		if (state.callStack.size() >= config.maxCallDepth()) throw ExecutionLimit.INSTANCE;
		Frame next = createFrame(node, init, List.of(), state.heap.currentAllocationMark());
		state.implicitClinitFrames.add(next);
		state.callStack.push(next);
	}

	private void collectDefaultInterfaces(ClassNode node, Set<String> seen, List<ClassNode> defaults, int depth) {
		if (depth > 128 || seen.size() > 1024) throw ExecutionLimit.INSTANCE;
		for (String name : node.interfaces) {
			if (!seen.add(name)) continue;
			ClassNode itf = resolver.resolve(name);
			if (itf == null) continue;
			collectDefaultInterfaces(itf, seen, defaults, depth + 1);
			for (MethodNode method : itf.methods) {
				if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
					defaults.add(itf);
					break;
				}
			}
		}
	}

	private void handleUnaryConditionalJump(
			@Nonnull VmState state,
			@Nonnull Frame frame,
			@Nonnull InstructionSite site,
			int opcode,
			@Nonnull LabelNode target,
			@Nonnull ColdValue a,
			int aOrigin,
			@Nullable Boolean taken,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		int visits = ctx.branchVisits.merge(site, 1, Integer::sum);
		if (visits > config.maxBranchVisits()) {
			ctx.truncatedByBudget = true;
			state.callStack.clear();
			return;
		}

		if (Boolean.TRUE.equals(taken)) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_TAKEN);
			frame.pc = frame.indexOf(target);
			return;
		}
		if (Boolean.FALSE.equals(taken)) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_FALLTHROUGH);
			frame.pc++;
			return;
		}

		ColdValue takenLocal = aOrigin >= 0 ? refineUnaryValue(opcode, a, true) : a;
		ColdValue fallLocal = aOrigin >= 0 ? refineUnaryValue(opcode, a, false) : a;
		if (takenLocal == null && fallLocal == null) {
			state.callStack.clear();
			return;
		}
		if (fallLocal == null) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_TAKEN);
			if (aOrigin >= 0 && takenLocal != null) {
				setLocal(frame, aOrigin, takenLocal);
			}
			frame.pc = frame.indexOf(target);
			return;
		}
		if (takenLocal == null) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_FALLTHROUGH);
			if (aOrigin >= 0) {
				setLocal(frame, aOrigin, fallLocal);
			}
			frame.pc++;
			return;
		}

		ctx.recordBranch(site, BranchOutcome.BOTH);
		if (worklist.size() >= MAX_QUEUED_STATES) {
			ctx.truncatedByBudget = true;
			if (aOrigin >= 0) {
				setLocal(frame, aOrigin, fallLocal);
			}
			frame.pc++;
			return;
		}
		VmState forked = state.copy();
		Frame forkedFrame = forked.callStack.peek();
		if (aOrigin >= 0) {
			setLocal(forkedFrame, aOrigin, takenLocal);
			setLocal(frame, aOrigin, fallLocal);
		}
		forkedFrame.pc = frame.indexOf(target);
		worklist.add(forked);
		frame.pc++;
	}

	private void handleBinaryConditionalJump(
			@Nonnull VmState state,
			@Nonnull Frame frame,
			@Nonnull InstructionSite site,
			int opcode,
			@Nonnull LabelNode target,
			@Nonnull ColdValue a,
			int aOrigin,
			@Nonnull ColdValue b,
			int bOrigin,
			@Nullable Boolean taken,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		int visits = ctx.branchVisits.merge(site, 1, Integer::sum);
		if (visits > config.maxBranchVisits()) {
			ctx.truncatedByBudget = true;
			state.callStack.clear();
			return;
		}

		if (Boolean.TRUE.equals(taken)) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_TAKEN);
			frame.pc = frame.indexOf(target);
			return;
		}
		if (Boolean.FALSE.equals(taken)) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_FALLTHROUGH);
			frame.pc++;
			return;
		}

		ColdValue takenA = aOrigin >= 0 ? refineBinaryLeft(opcode, a, b, true) : a;
		ColdValue fallA = aOrigin >= 0 ? refineBinaryLeft(opcode, a, b, false) : a;
		ColdValue takenB = bOrigin >= 0 ? refineBinaryRight(opcode, a, b, true) : b;
		ColdValue fallB = bOrigin >= 0 ? refineBinaryRight(opcode, a, b, false) : b;

		boolean takenFeasible = takenA != null && takenB != null;
		boolean fallFeasible = fallA != null && fallB != null;
		if (!takenFeasible && !fallFeasible) {
			state.callStack.clear();
			return;
		}
		if (!fallFeasible) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_TAKEN);
			if (aOrigin >= 0) setLocal(frame, aOrigin, takenA);
			if (bOrigin >= 0) setLocal(frame, bOrigin, takenB);
			frame.pc = frame.indexOf(target);
			return;
		}
		if (!takenFeasible) {
			ctx.recordBranch(site, BranchOutcome.ALWAYS_FALLTHROUGH);
			if (aOrigin >= 0) setLocal(frame, aOrigin, fallA);
			if (bOrigin >= 0) setLocal(frame, bOrigin, fallB);
			frame.pc++;
			return;
		}

		ctx.recordBranch(site, BranchOutcome.BOTH);
		if (worklist.size() >= MAX_QUEUED_STATES) {
			ctx.truncatedByBudget = true;
			if (aOrigin >= 0) setLocal(frame, aOrigin, fallA);
			if (bOrigin >= 0) setLocal(frame, bOrigin, fallB);
			frame.pc++;
			return;
		}
		VmState forked = state.copy();
		Frame forkedFrame = forked.callStack.peek();
		if (aOrigin >= 0) {
			setLocal(forkedFrame, aOrigin, takenA);
			setLocal(frame, aOrigin, fallA);
		}
		if (bOrigin >= 0) {
			setLocal(forkedFrame, bOrigin, takenB);
			setLocal(frame, bOrigin, fallB);
		}
		forkedFrame.pc = frame.indexOf(target);
		worklist.add(forked);
		frame.pc++;
	}

	@Nullable
	private static ColdValue refineUnaryValue(int opcode, @Nonnull ColdValue a, boolean taken) {
		if (opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL) {
			boolean wantNull = (opcode == Opcodes.IFNULL) == taken;
			if (wantNull) {
				if (a instanceof ColdValue.ObjectRef || (a instanceof ColdValue.UnknownValue u && u.nonNull())) {
					return null;
				}
				return new ColdValue.NullRef(a.provenance());
			} else {
				if (a instanceof ColdValue.NullRef) {
					return null;
				}
				String knownType = a instanceof ColdValue.UnknownValue u ? u.knownType()
						: (a instanceof ColdValue.ObjectRef r ? r.internalType() : null);
				return a instanceof ColdValue.ObjectRef ? a
						: new ColdValue.UnknownValue(ValueKind.REFERENCE, knownType, true, a.provenance());
			}
		}
		IntDomain d = IntDomain.fromValue(a);
		IntDomain refined = switch (opcode) {
			case Opcodes.IFEQ -> taken ? d.refineEqual(0) : d.refineNotEqual(0);
			case Opcodes.IFNE -> taken ? d.refineNotEqual(0) : d.refineEqual(0);
			case Opcodes.IFLT -> taken ? d.refineLessThan(0) : d.refineGreaterOrEqual(0);
			case Opcodes.IFGE -> taken ? d.refineGreaterOrEqual(0) : d.refineLessThan(0);
			case Opcodes.IFGT -> taken ? d.refineGreaterThan(0) : d.refineLessOrEqual(0);
			case Opcodes.IFLE -> taken ? d.refineLessOrEqual(0) : d.refineGreaterThan(0);
			default -> d;
		};
		return refined == null ? null : ColdValue.ofIntDomain(refined, a.provenance());
	}

	@Nullable
	private static ColdValue refineBinaryLeft(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, boolean taken) {
		if (opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE) {
			if (b instanceof ColdValue.NullRef) {
				int unaryOp = opcode == Opcodes.IF_ACMPEQ ? Opcodes.IFNULL : Opcodes.IFNONNULL;
				return refineUnaryValue(unaryOp, a, taken);
			}
			return a;
		}
		IntDomain da = IntDomain.fromValue(a);
		IntDomain db = IntDomain.fromValue(b);
		int effectiveOp = taken ? opcode : invertBinaryIntJump(opcode);
		IntDomain refined = refineIntAgainstDomain(da, db, effectiveOp);
		return refined == null ? null : ColdValue.ofIntDomain(refined, a.provenance());
	}

	@Nullable
	private static ColdValue refineBinaryRight(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, boolean taken) {
		if (opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE) {
			if (a instanceof ColdValue.NullRef) {
				int unaryOp = opcode == Opcodes.IF_ACMPEQ ? Opcodes.IFNULL : Opcodes.IFNONNULL;
				return refineUnaryValue(unaryOp, b, taken);
			}
			return b;
		}
		IntDomain da = IntDomain.fromValue(a);
		IntDomain db = IntDomain.fromValue(b);
		int effectiveOp = taken ? opcode : invertBinaryIntJump(opcode);
		int swappedOp = swapBinaryIntJump(effectiveOp);
		IntDomain refined = refineIntAgainstDomain(db, da, swappedOp);
		return refined == null ? null : ColdValue.ofIntDomain(refined, b.provenance());
	}

	@Nullable
	private static IntDomain refineIntAgainstDomain(@Nonnull IntDomain left, @Nonnull IntDomain right, int opcode) {
		Integer rightConst = right.asConstant();
		return switch (opcode) {
			case Opcodes.IF_ICMPEQ -> left.intersect(right);
			case Opcodes.IF_ICMPNE -> rightConst != null ? left.refineNotEqual(rightConst) : left;
			case Opcodes.IF_ICMPLT -> left.refineLessThan(right.max());
			case Opcodes.IF_ICMPLE -> left.refineLessOrEqual(right.max());
			case Opcodes.IF_ICMPGT -> left.refineGreaterThan(right.min());
			case Opcodes.IF_ICMPGE -> left.refineGreaterOrEqual(right.min());
			default -> left;
		};
	}

	private static int invertBinaryIntJump(int opcode) {
		return switch (opcode) {
			case Opcodes.IF_ICMPEQ -> Opcodes.IF_ICMPNE;
			case Opcodes.IF_ICMPNE -> Opcodes.IF_ICMPEQ;
			case Opcodes.IF_ICMPLT -> Opcodes.IF_ICMPGE;
			case Opcodes.IF_ICMPGE -> Opcodes.IF_ICMPLT;
			case Opcodes.IF_ICMPGT -> Opcodes.IF_ICMPLE;
			case Opcodes.IF_ICMPLE -> Opcodes.IF_ICMPGT;
			default -> opcode;
		};
	}

	private static int swapBinaryIntJump(int opcode) {
		return switch (opcode) {
			case Opcodes.IF_ICMPLT -> Opcodes.IF_ICMPGT;
			case Opcodes.IF_ICMPLE -> Opcodes.IF_ICMPGE;
			case Opcodes.IF_ICMPGT -> Opcodes.IF_ICMPLT;
			case Opcodes.IF_ICMPGE -> Opcodes.IF_ICMPLE;
			default -> opcode;
		};
	}

	private void dispatchSwitchTargets(VmState state, Frame frame, InstructionSite site, int origin,
	                                   ColdValue key, Set<LabelNode> targets, ExecContext ctx) {
		for (LabelNode target : targets) ctx.recordSwitchTarget(site, target);
		if (targets.size() == 1) {
			frame.pc = frame.indexOf(targets.iterator().next());
			return;
		}
		if (ctx.branchVisits.merge(site, 1, Integer::sum) > config.maxBranchVisits() ||
				ctx.worklist.size() + targets.size() - 1 > MAX_QUEUED_STATES) throw ExecutionLimit.INSTANCE;

		// A label can have multiple keys and may also be the default. Join all of its incoming values.
		Map<LabelNode, IntDomain> cases = new HashMap<>();
		if (origin >= 0) {
			AbstractInsnNode insn = frame.method.instructions.get(frame.pc);
			IntDomain domain = IntDomain.fromValue(key);
			if (insn instanceof TableSwitchInsnNode table) {
				for (int i = 0; i < table.labels.size(); i++) {
					int k = table.min + i;
					if (domain.contains(k)) cases.merge(table.labels.get(i), IntDomain.constant(k), IntDomain::join);
				}
				cases.remove(table.dflt);
			} else if (insn instanceof LookupSwitchInsnNode lookup) {
				for (int i = 0; i < lookup.labels.size(); i++) {
					int k = lookup.keys.get(i);
					if (domain.contains(k)) cases.merge(lookup.labels.get(i), IntDomain.constant(k), IntDomain::join);
				}
				cases.remove(lookup.dflt);
			}
		}

		int remaining = targets.size();
		for (LabelNode target : targets) {
			VmState branch = --remaining == 0 ? state : state.copy();
			Frame successor = branch.callStack.peek();
			IntDomain refined = cases.get(target);
			if (refined != null) setLocal(successor, origin, ColdValue.ofIntDomain(refined, key.provenance()));
			successor.pc = frame.indexOf(target);
			if (branch != state) ctx.worklist.add(branch);
		}
	}

	@Nullable
	private Boolean assignable(ColdValue value, String target) {
		if (value instanceof ColdValue.ObjectRef ref) return hierarchy.isAssignable(ref.internalType(), target);
		if (value instanceof ColdValue.UnknownValue unknown && unknown.knownType() != null &&
				Boolean.TRUE.equals(hierarchy.isAssignable(unknown.knownType(), target))) return true;
		return null;
	}

	private static ColdValue allocateArray(ColdHeap heap, String desc, int[] counts, int level, Provenance provenance) {
		if (counts[level] < 0) return new ColdValue.UnknownValue(ValueKind.REFERENCE, desc, true, provenance);
		String element = desc.substring(1);
		HeapObject.HeapArray array = heap.newArray(element, counts[level]);
		if (level + 1 < counts.length) {
			for (int i = 0; i < array.length(); i++)
				array.elements()[i] = allocateArray(heap, element, counts, level + 1, provenance);
		}
		return new ColdValue.ObjectRef(array.id(), desc, provenance);
	}

	private boolean nullFault(VmState state, ExecContext ctx, ColdValue reference) {
		return !ColdValue.isGuaranteedNonNull(reference) &&
				fault(state, ctx, "java/lang/NullPointerException", reference instanceof ColdValue.NullRef);
	}

	/** A definite fault replaces this path. A possible one only forks if a handler can catch it. */
	private boolean fault(VmState state, ExecContext ctx, String type, boolean definite) {
		dispatchException(state, ctx, null, type, definite);
		return definite;
	}

	/**
	 * Search protected ranges in table order at the throwing PC, then at each outstanding invoke PC.
	 * Inexact catch matches keep both possibilities. An exceptional invocation may never be folded away.
	 */
	private void dispatchException(VmState state, ExecContext ctx, @Nullable ColdValue thrown,
	                               @Nullable String exactType, boolean definite) {
		Frame current = state.callStack.peek();
		Provenance p = thrown == null ? provenanceAt(current.currentSite()) : thrown.provenance();
		int depth = 0;
		for (Frame frame : state.callStack) {
			AbstractInsnNode insn = frame.method.instructions.get(frame.pc);
			if (insn instanceof MethodInsnNode || insn instanceof InvokeDynamicInsnNode)
				ctx.recordImpureCall(frame.currentSite());
			for (TryCatchBlockNode tcb : frame.method.tryCatchBlocks) {
				if (frame.pc < frame.indexOf(tcb.start) || frame.pc >= frame.indexOf(tcb.end)) continue;
				Boolean matches = null;
				if (tcb.type == null || tcb.type.equals("java/lang/Throwable")) matches = true;
				else if (exactType != null) matches = hierarchy.isAssignable(exactType, tcb.type);
				else if (thrown != null) matches = assignable(thrown, tcb.type);
				if (Boolean.FALSE.equals(matches)) continue;

				boolean reuse = definite && Boolean.TRUE.equals(matches);
				if (!reuse && ctx.worklist.size() >= MAX_QUEUED_STATES) throw ExecutionLimit.INSTANCE;
				VmState caught = reuse ? state : state.copy();
				for (int i = 0; i < depth; i++) {
					Frame exited = caught.callStack.pop();
					if (caught.implicitClinitFrames.remove(exited)) caught.heap.markErroneous(exited.owner.name);
					caught.callStack.peek().hasSideEffects |= exited.hasSideEffects;
				}
				Frame target = caught.callStack.peek();
				target.clearStack();
				ColdValue value = thrown;
				if (value == null && exactType != null) {
					HeapObject.HeapInstance exception = caught.heap.newInstance(exactType);
					value = new ColdValue.ObjectRef(exception.id(), exactType, p);
				} else if (!(value instanceof ColdValue.ObjectRef)) {
					value = new ColdValue.UnknownValue(ValueKind.REFERENCE,
							tcb.type == null ? "java/lang/Throwable" : tcb.type, true, p);
				}
				target.push(value);
				target.pc = target.indexOf(tcb.handler);
				if (!reuse) ctx.worklist.add(caught);
				if (Boolean.TRUE.equals(matches)) return;
			}

			// Leaving the activation exceptionally is observable even if another path returns a constant.
			frame.hasSideEffects = true;
			if (state.implicitClinitFrames.contains(frame)) {
				if (!definite || exactType == null) throw ExecutionLimit.INSTANCE;
				Boolean error = hierarchy.isAssignable(exactType, "java/lang/Error");
				if (error == null) throw ExecutionLimit.INSTANCE;
				if (!error) {
					thrown = null;
					exactType = "java/lang/ExceptionInInitializerError";
				}
			}
			depth++;
		}
		ctx.exceptionalExit = true;
		if (definite) state.callStack.clear();
	}

	@Nonnull
	private static Frame createFrame(
			@Nonnull ClassNode owner,
			@Nonnull MethodNode method,
			@Nonnull List<ColdValue> args,
			int heapWaterMark
	) {
		int needed = 0;
		for (ColdValue arg : args) {
			needed += arg.kind().category();
		}
		ColdValue[] locals = new ColdValue[Math.max(method.maxLocals, needed) + 4];
		int slot = 0;
		for (ColdValue arg : args) {
			locals[slot] = arg;
			slot += arg.kind().category();
		}
		return new Frame(owner, method, locals, heapWaterMark);
	}

	private static void pushProduced(
			@Nonnull Frame frame,
			@Nonnull ExecContext ctx,
			@Nonnull InstructionSite site,
			@Nonnull ColdValue value
	) {
		pushProduced(frame, ctx, site, value, -1);
	}

	private static void pushProduced(
			@Nonnull Frame frame,
			@Nonnull ExecContext ctx,
			@Nonnull InstructionSite site,
			@Nonnull ColdValue value,
			int localOrigin
	) {
		ctx.recordProduced(site, value);
		frame.push(value, localOrigin);
	}

	@Nonnull
	private static ColdValue getLocal(@Nonnull Frame frame, int index, int loadOpcode) {
		ColdValue val = index >= 0 && index < frame.locals.length ? frame.locals[index] : null;
		if (val != null) {
			return val;
		}
		ValueKind kind = switch (loadOpcode) {
			case Opcodes.LLOAD -> ValueKind.LONG;
			case Opcodes.FLOAD -> ValueKind.FLOAT;
			case Opcodes.DLOAD -> ValueKind.DOUBLE;
			case Opcodes.ALOAD -> ValueKind.REFERENCE;
			default -> ValueKind.INT;
		};
		return new ColdValue.UnknownValue(kind, null, Provenance.EMPTY);
	}

	private static void setLocal(@Nonnull Frame frame, int index, @Nonnull ColdValue value) {
		int width = value.getSize();
		if (index < 0 || index + width > frame.locals.length) throw ExecutionLimit.INSTANCE;
		// Writing either half of an existing category-two local invalidates the old value.
		if (index > 0 && frame.locals[index - 1] != null && frame.locals[index - 1].getSize() == 2) {
			frame.locals[index - 1] = null;
			frame.invalidateLocalOrigin(index - 1);
		}
		if (width == 2) {
			frame.locals[index + 1] = null;
			frame.invalidateLocalOrigin(index + 1);
		}
		frame.locals[index] = value;
	}

	@Nonnull
	private ColdValue valueFromLdc(@Nonnull Object cst, @Nonnull ColdHeap heap, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site);
		if (cst instanceof Integer i) {
			return new ColdValue.ConcreteInt(i, p);
		}
		if (cst instanceof Long l) {
			return new ColdValue.ConcreteLong(l, p);
		}
		if (cst instanceof Float f) {
			return new ColdValue.ConcreteFloat(f, p);
		}
		if (cst instanceof Double d) {
			return new ColdValue.ConcreteDouble(d, p);
		}
		if (cst instanceof String s) {
			HeapObject.HeapString hs = heap.internString(s);
			return new ColdValue.ObjectRef(hs.id(), "java/lang/String", p);
		}
		if (cst instanceof Type type) {
			if (type.getSort() == Type.METHOD)
				return new ColdValue.ObjectRef(heap.methodType(type).id(), "java/lang/invoke/MethodType", p);
			return new ColdValue.ObjectRef(heap.classToken(type).id(), "java/lang/Class", p);
		}
		if (cst instanceof Handle handle) {
			return new ColdValue.ObjectRef(heap.newHandle(handle).id(), "java/lang/invoke/MethodHandle", p);
		}
		if (cst instanceof ConstantDynamic cd) {
			Type t = Type.getType(cd.getDescriptor());
			String knownType = t.getSort() == Type.OBJECT ? t.getInternalName() : null;
			return new ColdValue.UnknownValue(ValueKind.fromAsmType(t), knownType, p);
		}
		return new ColdValue.UnknownValue(ValueKind.REFERENCE, null, p);
	}

	@Nonnull
	private static String primitiveArrayElementDesc(int operand) {
		return switch (operand) {
			case Opcodes.T_BOOLEAN -> "Z";
			case Opcodes.T_CHAR -> "C";
			case Opcodes.T_FLOAT -> "F";
			case Opcodes.T_DOUBLE -> "D";
			case Opcodes.T_BYTE -> "B";
			case Opcodes.T_SHORT -> "S";
			case Opcodes.T_INT -> "I";
			case Opcodes.T_LONG -> "J";
			default -> "I";
		};
	}

	@Nonnull
	private static ValueKind arrayLoadKind(int opcode) {
		return switch (opcode) {
			case Opcodes.LALOAD -> ValueKind.LONG;
			case Opcodes.FALOAD -> ValueKind.FLOAT;
			case Opcodes.DALOAD -> ValueKind.DOUBLE;
			case Opcodes.AALOAD -> ValueKind.REFERENCE;
			default -> ValueKind.INT;
		};
	}

	private static final class VmState {
		final Deque<Frame> callStack;
		final ColdHeap heap;
		final Set<Frame> implicitClinitFrames;

		final Map<Integer, Integer> monitors = new HashMap<>();

		VmState(@Nonnull ColdHeap heap) {
			this.callStack = new ArrayDeque<>();
			this.heap = heap;
			this.implicitClinitFrames = new LinkedHashSet<>();
		}

		@Nonnull
		VmState copy() {
			int slots = 0;
			for (Frame frame : callStack) slots += frame.locals.length + 2 * frame.stack.size();
			VmState fork = new VmState(heap.fork(slots));
			for (Frame frame : callStack) {
				Frame copied = frame.copy();
				fork.callStack.addLast(copied);
				if (implicitClinitFrames.contains(frame)) fork.implicitClinitFrames.add(copied);
			}
			fork.monitors.putAll(monitors);
			return fork;
		}
	}

	private final class ExecContext {
		final ArrayDeque<VmState> worklist = new ArrayDeque<>();
		final boolean analysis;
		ColdHeap completedHeap;
		boolean exceptionalExit;
		boolean externalEffects;

		ExecContext(boolean analysis) {
			this.analysis = analysis;
		}

		@Nullable
		ColdValue returnValue;
		@Nullable
		ColdHeap currentHeap;
		final Map<InstructionSite, ColdValue> producedValues = new HashMap<>();
		final Map<InstructionSite, String> producedStrings = new HashMap<>();
		final Set<InstructionSite> nonConstantStringSites = new HashSet<>();
		final Map<InstructionSite, BranchOutcome> branchOutcomes = new HashMap<>();
		final Map<InstructionSite, Set<LabelNode>> switchTargets = new HashMap<>();
		final Set<InstructionSite> reachedSites = new LinkedHashSet<>();
		final Set<InstructionSite> impureCallSites = new LinkedHashSet<>();
		final Set<MethodKey> calledMethods = new LinkedHashSet<>();
		final Map<MethodKey, ObservedCallArgs> observedCallArgs = new HashMap<>();
		final Map<InstructionSite, Integer> branchVisits = new HashMap<>();
		boolean truncatedByBudget;
		int stepsExecuted;

		void recordImpureCall(@Nonnull InstructionSite site) {
			if (trackInstructions) {
				impureCallSites.add(site);
			}
		}

		void complete(ColdHeap heap, @Nullable ColdValue value) {
			if (completedHeap == null) {
				completedHeap = heap;
				returnValue = value;
				return;
			}
			if (returnValue != null && value != null) {
				ColdValue joined = ColdValue.join(returnValue, value);
				if (returnValue instanceof ColdValue.ObjectRef a && value instanceof ColdValue.ObjectRef b) {
					if (completedHeap.getObject(a.heapId()) instanceof HeapObject.HeapString x &&
							heap.getObject(b.heapId()) instanceof HeapObject.HeapString y && x.value().equals(y.value()))
						joined = a.withProvenance(joined.provenance());
					else
						joined = new ColdValue.UnknownValue(ValueKind.REFERENCE,
								a.internalType().equals(b.internalType()) ? a.internalType() : null, true, joined.provenance());
				}
				returnValue = joined;
			}
			completedHeap.joinStatics(heap);
		}

		void recordCallArgs(@Nonnull MethodKey key, @Nonnull ObservedCallArgs args) {
			observedCallArgs.merge(key, args, ObservedCallArgs::join);
		}

		void recordProduced(@Nonnull InstructionSite site, @Nonnull ColdValue value) {
			if (!trackInstructions) {
				return;
			}
			producedValues.merge(site, value, ColdValue::join);
			if (currentHeap != null && value instanceof ColdValue.ObjectRef ref
					&& currentHeap.getObject(ref.heapId()) instanceof HeapObject.HeapString hs) {
				if (!nonConstantStringSites.contains(site)) {
					String existing = producedStrings.get(site);
					if (existing == null) {
						producedStrings.put(site, hs.value());
					} else if (!existing.equals(hs.value())) {
						producedStrings.remove(site);
						nonConstantStringSites.add(site);
					}
				}
			} else {
				producedStrings.remove(site);
				nonConstantStringSites.add(site);
			}
		}

		void recordBranch(@Nonnull InstructionSite site, @Nonnull BranchOutcome outcome) {
			if (trackInstructions) {
				branchOutcomes.merge(site, outcome, BranchOutcome::merge);
			}
		}

		void recordSwitchTarget(@Nonnull InstructionSite site, @Nonnull LabelNode target) {
			if (trackInstructions) {
				switchTargets.computeIfAbsent(site, ignored -> new LinkedHashSet<>()).add(target);
			}
		}
	}
}
