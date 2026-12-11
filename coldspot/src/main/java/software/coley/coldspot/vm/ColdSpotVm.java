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
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Sandboxed partial-evaluating / abstract JVM bytecode interpreter.
 */
public final class ColdSpotVm {
	private static final int MAX_QUEUED_STATES = 64;
	private final ClassResolver resolver;
	private final ColdConfig config;
	private final boolean trackInstructions;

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
		this.resolver = resolver;
		this.config = config;
		this.trackInstructions = trackInstructions;
	}

	@Nonnull
	private Provenance provenanceAt(@Nonnull InstructionSite site, Provenance... dependencies) {
		return trackInstructions ? Provenance.of(site, dependencies) : Provenance.EMPTY;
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
		MethodNode methodNode = findMethod(ownerNode, name, desc);
		if (methodNode == null) {
			throw new IllegalArgumentException("Method not found: " + owner + "." + name + desc);
		}
		return execute(ownerNode, methodNode, args);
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
				args.add(new ColdValue.UnknownValue(ValueKind.REFERENCE, owner.name, Provenance.EMPTY));
			}
			for (Type argType : Type.getArgumentTypes(method.desc)) {
				String knownType = argType.getSort() == Type.OBJECT ? argType.getInternalName() : null;
				args.add(new ColdValue.UnknownValue(ValueKind.fromAsmType(argType), knownType, Provenance.EMPTY));
			}
		}
		return execute(owner, method, args, initialHeap);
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
		ExecContext ctx = new ExecContext();
		Frame rootFrame = createFrame(owner, method, args, initialHeap.currentAllocationMark());

		Deque<Frame> initialStack = new ArrayDeque<>();
		initialStack.push(rootFrame);

		ArrayDeque<VmState> worklist = new ArrayDeque<>();
		worklist.add(new VmState(initialStack, initialHeap, false));

		ColdHeap lastHeap = initialHeap;
		while (!worklist.isEmpty()) {
			if (ctx.stepsExecuted >= config.maxSteps()) {
				ctx.truncatedByBudget = true;
				break;
			}
			VmState state = worklist.poll();
			lastHeap = state.heap;
			runState(state, ctx, worklist);
		}

		return new ExecutionResult(
				ctx.returnValue,
				lastHeap,
				ctx.producedValues,
				ctx.producedStrings,
				ctx.branchOutcomes,
				ctx.switchTargets,
				ctx.reachedSites,
				ctx.impureCallSites,
				ctx.calledMethods,
				ctx.observedCallArgs,
				ctx.truncatedByBudget,
				ctx.stepsExecuted
		);
	}

	private void runState(
			@Nonnull VmState state,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		while (!state.callStack.isEmpty()) {
			if (ctx.stepsExecuted >= config.maxSteps()) {
				ctx.truncatedByBudget = true;
				return;
			}
			Frame frame = state.callStack.peek();
			InsnList insns = frame.method.instructions;
			if (frame.pc < 0 || frame.pc >= insns.size()) {
				state.callStack.pop();
				continue;
			}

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
					pushProduced(frame, ctx, site, valueFromLdc(ldc.cst, state.heap, site));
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
				case Opcodes.POP -> {
					frame.pop();
					frame.pc++;
				}
				case Opcodes.POP2 -> {
					ColdValue top = frame.pop();
					if (top.kind().category() == 1) {
						frame.pop();
					}
					frame.pc++;
				}
				case Opcodes.DUP -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					frame.push(v1, o1);
					frame.push(v1, o1);
					frame.pc++;
				}
				case Opcodes.DUP_X1 -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					int o2 = frame.peekOrigin();
					ColdValue v2 = frame.pop();
					frame.push(v1, o1);
					frame.push(v2, o2);
					frame.push(v1, o1);
					frame.pc++;
				}
				case Opcodes.DUP_X2 -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					int o2 = frame.peekOrigin();
					ColdValue v2 = frame.pop();
					if (v2.kind().category() == 2) {
						frame.push(v1, o1);
						frame.push(v2, o2);
						frame.push(v1, o1);
					} else {
						int o3 = frame.peekOrigin();
						ColdValue v3 = frame.pop();
						frame.push(v1, o1);
						frame.push(v3, o3);
						frame.push(v2, o2);
						frame.push(v1, o1);
					}
					frame.pc++;
				}
				case Opcodes.DUP2 -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					if (v1.kind().category() == 2) {
						frame.push(v1, o1);
						frame.push(v1, o1);
					} else {
						int o2 = frame.peekOrigin();
						ColdValue v2 = frame.pop();
						frame.push(v2, o2);
						frame.push(v1, o1);
						frame.push(v2, o2);
						frame.push(v1, o1);
					}
					frame.pc++;
				}
				case Opcodes.DUP2_X1 -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					int o2 = frame.peekOrigin();
					ColdValue v2 = frame.pop();
					if (v1.kind().category() == 2) {
						frame.push(v1, o1);
						frame.push(v2, o2);
						frame.push(v1, o1);
					} else {
						int o3 = frame.peekOrigin();
						ColdValue v3 = frame.pop();
						frame.push(v2, o2);
						frame.push(v1, o1);
						frame.push(v3, o3);
						frame.push(v2, o2);
						frame.push(v1, o1);
					}
					frame.pc++;
				}
				case Opcodes.DUP2_X2 -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					int o2 = frame.peekOrigin();
					ColdValue v2 = frame.pop();
					if (v1.kind().category() == 2) {
						if (v2.kind().category() == 2) {
							frame.push(v1, o1);
							frame.push(v2, o2);
							frame.push(v1, o1);
						} else {
							int o3 = frame.peekOrigin();
							ColdValue v3 = frame.pop();
							frame.push(v1, o1);
							frame.push(v3, o3);
							frame.push(v2, o2);
							frame.push(v1, o1);
						}
					} else {
						int o3 = frame.peekOrigin();
						ColdValue v3 = frame.pop();
						if (v3.kind().category() == 2) {
							frame.push(v2, o2);
							frame.push(v1, o1);
							frame.push(v3, o3);
							frame.push(v2, o2);
							frame.push(v1, o1);
						} else {
							int o4 = frame.peekOrigin();
							ColdValue v4 = frame.pop();
							frame.push(v2, o2);
							frame.push(v1, o1);
							frame.push(v4, o4);
							frame.push(v3, o3);
							frame.push(v2, o2);
							frame.push(v1, o1);
						}
					}
					frame.pc++;
				}
				case Opcodes.SWAP -> {
					int o1 = frame.peekOrigin();
					ColdValue v1 = frame.pop();
					int o2 = frame.peekOrigin();
					ColdValue v2 = frame.pop();
					frame.push(v1, o1);
					frame.push(v2, o2);
					frame.pc++;
				}
				case Opcodes.IADD, Opcodes.ISUB, Opcodes.IMUL, Opcodes.IDIV, Opcodes.IREM,
						Opcodes.ISHL, Opcodes.ISHR, Opcodes.IUSHR, Opcodes.IAND, Opcodes.IOR, Opcodes.IXOR -> {
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					pushProduced(frame, ctx, site, evalIntBinary(opcode, a, b, site));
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
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					pushProduced(frame, ctx, site, evalLongBinary(opcode, a, b, site));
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
					pushProduced(frame, ctx, site, evalFloatBinary(opcode, a, b, site));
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
					pushProduced(frame, ctx, site, evalDoubleBinary(opcode, a, b, site));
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
					pushProduced(frame, ctx, site, evalConversion(opcode, a, site));
					frame.pc++;
				}
				case Opcodes.LCMP, Opcodes.FCMPL, Opcodes.FCMPG, Opcodes.DCMPL, Opcodes.DCMPG -> {
					ColdValue b = frame.pop();
					ColdValue a = frame.pop();
					pushProduced(frame, ctx, site, evalComparison(opcode, a, b, site));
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
					Boolean taken = evalBinaryJump(opcode, a, b);
					handleBinaryConditionalJump(state, frame, site, opcode, ji.label, a, aOrigin, b, bOrigin, taken, ctx, worklist);
				}
				case Opcodes.GOTO -> {
					JumpInsnNode ji = (JumpInsnNode) insn;
					frame.pc = frame.indexOf(ji.label);
				}
				case Opcodes.TABLESWITCH -> {
					TableSwitchInsnNode ts = (TableSwitchInsnNode) insn;
					ColdValue key = frame.pop();
					if (key instanceof ColdValue.ConcreteInt ci) {
						int idx = ci.value() - ts.min;
						LabelNode target = (idx >= 0 && idx < ts.labels.size()) ? ts.labels.get(idx) : ts.dflt;
						ctx.recordSwitchTarget(site, target);
						frame.pc = frame.indexOf(target);
					} else {
						handleTableSwitch(state, frame, site, ts, key, ctx, worklist);
					}
				}
				case Opcodes.LOOKUPSWITCH -> {
					LookupSwitchInsnNode ls = (LookupSwitchInsnNode) insn;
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
						handleLookupSwitch(state, frame, site, ls, key, ctx, worklist);
					}
				}
				case Opcodes.NEWARRAY -> {
					IntInsnNode ii = (IntInsnNode) insn;
					ColdValue count = frame.pop();
					Provenance p = provenanceAt(site, count.provenance());
					String elemDesc = primitiveArrayElementDesc(ii.operand);
					if (count instanceof ColdValue.ConcreteInt ci && ci.value() >= 0 && ci.value() <= 1_000_000) {
						HeapObject.HeapArray arr = state.heap.newArray(elemDesc, ci.value());
						pushProduced(frame, ctx, site, new ColdValue.ObjectRef(arr.id(), "[" + elemDesc, p));
					} else {
						pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.REFERENCE, "[" + elemDesc, p));
					}
					frame.pc++;
				}
				case Opcodes.ANEWARRAY -> {
					TypeInsnNode ti = (TypeInsnNode) insn;
					ColdValue count = frame.pop();
					Provenance p = provenanceAt(site, count.provenance());
					String arrayType = ti.desc.startsWith("[") ? "[" + ti.desc : "[L" + ti.desc + ";";
					if (count instanceof ColdValue.ConcreteInt ci && ci.value() >= 0 && ci.value() <= 1_000_000) {
						HeapObject.HeapArray arr = state.heap.newArray("L" + ti.desc + ";", ci.value());
						pushProduced(frame, ctx, site, new ColdValue.ObjectRef(arr.id(), arrayType, p));
					} else {
						pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.REFERENCE, arrayType, p));
					}
					frame.pc++;
				}
				case Opcodes.MULTIANEWARRAY -> {
					MultiANewArrayInsnNode ma = (MultiANewArrayInsnNode) insn;
					Provenance[] deps = new Provenance[ma.dims];
					for (int i = ma.dims - 1; i >= 0; i--) {
						deps[i] = frame.pop().provenance();
					}
					pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.REFERENCE, ma.desc, provenanceAt(site, deps)));
					frame.pc++;
				}
				case Opcodes.ARRAYLENGTH -> {
					ColdValue arrVal = frame.pop();
					Provenance p = provenanceAt(site, arrVal.provenance());
					if (arrVal instanceof ColdValue.ObjectRef ref
							&& state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray arr) {
						pushProduced(frame, ctx, site, new ColdValue.ConcreteInt(arr.length(), p));
					} else {
						pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.INT, null, p));
					}
					frame.pc++;
				}
				case Opcodes.IALOAD, Opcodes.LALOAD, Opcodes.FALOAD, Opcodes.DALOAD,
						Opcodes.AALOAD, Opcodes.BALOAD, Opcodes.CALOAD, Opcodes.SALOAD -> {
					ColdValue indexVal = frame.pop();
					ColdValue arrVal = frame.pop();
					Provenance p = provenanceAt(site, arrVal.provenance(), indexVal.provenance());
					ValueKind kind = arrayLoadKind(opcode);
					if (arrVal instanceof ColdValue.ObjectRef ref
							&& indexVal instanceof ColdValue.ConcreteInt idx
							&& state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray arr
							&& idx.value() >= 0 && idx.value() < arr.length()) {
						ColdValue elem = arr.elements()[idx.value()];
						pushProduced(frame, ctx, site, elem.withProvenance(Provenance.merge(p, elem.provenance())));
					} else {
						pushProduced(frame, ctx, site, new ColdValue.UnknownValue(kind, null, p));
					}
					frame.pc++;
				}
				case Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
						Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE -> {
					ColdValue val = frame.pop();
					ColdValue indexVal = frame.pop();
					ColdValue arrVal = frame.pop();
					if (arrVal instanceof ColdValue.ObjectRef ref) {
						if (ref.heapId() < frame.heapWaterMark) {
							frame.hasSideEffects = true;
						}
						if (indexVal instanceof ColdValue.ConcreteInt idx
								&& state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapArray arr
								&& idx.value() >= 0 && idx.value() < arr.length()) {
							Provenance p = provenanceAt(site, val.provenance(), indexVal.provenance());
							arr.elements()[idx.value()] = val.withProvenance(p);
						}
					} else {
						frame.hasSideEffects = true;
					}
					frame.pc++;
				}
				case Opcodes.GETSTATIC -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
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
					if (maybeTriggerClinit(state, fi.owner)) {
						continue;
					}
					ColdValue val = state.heap.getStaticField(new FieldKey(fi.owner, fi.name, fi.desc));
					ColdValue loaded = val.withProvenance(provenanceAt(site, val.provenance()));
					pushProduced(frame, ctx, site, loaded);
					frame.pc++;
				}
				case Opcodes.PUTSTATIC -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
					if (maybeTriggerClinit(state, fi.owner)) {
						continue;
					}
					frame.hasSideEffects = true;
					ColdValue val = frame.pop();
					state.heap.putStaticField(new FieldKey(fi.owner, fi.name, fi.desc),
							val.withProvenance(provenanceAt(site, val.provenance())));
					frame.pc++;
				}
				case Opcodes.GETFIELD -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
					ColdValue obj = frame.pop();
					Provenance p = provenanceAt(site, obj.provenance());
					if (obj instanceof ColdValue.ObjectRef ref
							&& state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance inst) {
						ColdValue val = inst.getField(fi.name, fi.desc);
						pushProduced(frame, ctx, site, val.withProvenance(Provenance.merge(p, val.provenance())));
					} else {
						Type t = Type.getType(fi.desc);
						String knownType = t.getSort() == Type.OBJECT ? t.getInternalName() : null;
						pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.fromAsmType(t), knownType, p));
					}
					frame.pc++;
				}
				case Opcodes.PUTFIELD -> {
					FieldInsnNode fi = (FieldInsnNode) insn;
					ColdValue val = frame.pop();
					ColdValue obj = frame.pop();
					if (obj instanceof ColdValue.ObjectRef ref) {
						if (ref.heapId() < frame.heapWaterMark) {
							frame.hasSideEffects = true;
						}
						if (state.heap.getObject(ref.heapId()) instanceof HeapObject.HeapInstance inst) {
							inst.putField(fi.name, fi.desc, val.withProvenance(provenanceAt(site, val.provenance())));
						}
					} else {
						frame.hasSideEffects = true;
					}
					frame.pc++;
				}
				case Opcodes.NEW -> {
					TypeInsnNode ti = (TypeInsnNode) insn;
					if (maybeTriggerClinit(state, ti.desc)) {
						continue;
					}
					HeapObject.HeapInstance inst = state.heap.newInstance(ti.desc);
					pushProduced(frame, ctx, site, new ColdValue.ObjectRef(inst.id(), ti.desc, provenanceAt(site)));
					frame.pc++;
				}
				case Opcodes.CHECKCAST -> {
					// Keep the value on the stack with updated provenance.
					ColdValue val = frame.pop();
					pushProduced(frame, ctx, site, val.withProvenance(provenanceAt(site, val.provenance())));
					frame.pc++;
				}
				case Opcodes.INSTANCEOF -> {
					TypeInsnNode ti = (TypeInsnNode) insn;
					ColdValue val = frame.pop();
					Provenance p = provenanceAt(site, val.provenance());
					ColdValue res;
					if (val instanceof ColdValue.NullRef) {
						res = new ColdValue.ConcreteInt(0, p);
					} else if (val instanceof ColdValue.ObjectRef ref && ref.internalType().equals(ti.desc)) {
						res = new ColdValue.ConcreteInt(1, p);
					} else if (val instanceof ColdValue.UnknownValue u && u.nonNull() && ti.desc.equals(u.knownType())) {
						res = new ColdValue.ConcreteInt(1, p);
					} else {
						res = new ColdValue.UnknownValue(ValueKind.INT, null, p);
					}
					pushProduced(frame, ctx, site, res);
					frame.pc++;
				}
				case Opcodes.INVOKESTATIC, Opcodes.INVOKEVIRTUAL, Opcodes.INVOKESPECIAL, Opcodes.INVOKEINTERFACE -> {
					MethodInsnNode mi = (MethodInsnNode) insn;
					if (opcode == Opcodes.INVOKESTATIC && maybeTriggerClinit(state, mi.owner)) {
						continue;
					}
					handleInvoke(state, frame, mi, site, ctx);
				}
				case Opcodes.INVOKEDYNAMIC -> {
					InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) insn;
					Type[] argTypes = Type.getArgumentTypes(indy.desc);
					Provenance[] deps = new Provenance[argTypes.length];
					for (int i = argTypes.length - 1; i >= 0; i--) {
						deps[i] = frame.pop().provenance();
					}
					Type retType = Type.getReturnType(indy.desc);
					if (retType.getSort() != Type.VOID) {
						String knownType = retType.getSort() == Type.OBJECT ? retType.getInternalName() : null;
						pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.fromAsmType(retType), knownType, provenanceAt(site, deps)));
					}
					frame.pc++;
				}
				case Opcodes.IRETURN, Opcodes.LRETURN, Opcodes.FRETURN, Opcodes.DRETURN, Opcodes.ARETURN -> {
					ColdValue ret = frame.pop();
					ColdValue withSite = ret.withProvenance(provenanceAt(site, ret.provenance()));
					boolean calleeHadSideEffects = frame.hasSideEffects;
					state.callStack.pop();
					if (state.callStack.isEmpty()) {
						ctx.joinReturn(withSite);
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
					if (!state.callStack.isEmpty() && !wasImplicitClinit) {
						Frame caller = state.callStack.peek();
						if (calleeHadSideEffects) {
							caller.hasSideEffects = true;
							ctx.recordImpureCall(caller.currentSite());
						}
						caller.pc++;
					}
				}
				case Opcodes.ATHROW -> {
					ColdValue ex = frame.pop();
					if (!dispatchException(frame, ex)) {
						state.callStack.pop();
						for (Frame remaining : state.callStack) {
							remaining.hasSideEffects = true;
							ctx.recordImpureCall(remaining.currentSite());
						}
						return;
					}
				}
				case Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> {
					frame.pop();
					frame.pc++;
				}
				default -> {
					// Unsupported opcode: terminate this path conservatively.
					return;
				}
			}
		}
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
				mi.owner, mi.name, mi.desc, receiver, args, state.heap, frame.heapWaterMark, site, callProv);
		if (shim.isPresent()) {
			if (shim.get().mutatedExternalHeap()) {
				frame.hasSideEffects = true;
				ctx.recordImpureCall(site);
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
		if (mi.getOpcode() == Opcodes.INVOKEVIRTUAL && receiver instanceof ColdValue.ObjectRef ref) {
			lookupOwner = ref.internalType();
		}
		ResolvedMethod resolved = resolveMethod(lookupOwner, mi.name, mi.desc);
		if (resolved == null && !lookupOwner.equals(mi.owner)) {
			resolved = resolveMethod(mi.owner, mi.name, mi.desc);
		}

		if (resolved != null && resolved.method.instructions.size() > 0) {
			List<ColdValue> calleeArgs = new ArrayList<>(args.size() + 1);
			if (receiver != null) {
				calleeArgs.add(receiver);
			}
			calleeArgs.addAll(args);
			MethodKey targetKey = new MethodKey(resolved.owner.name, resolved.method.name, resolved.method.desc);
			ctx.calledMethods.add(targetKey);
			ctx.recordCallArgs(targetKey, ObservedCallArgs.fromCallSite(calleeArgs, state.heap));

			if (state.callStack.size() >= config.maxCallDepth()) {
				ctx.truncatedByBudget = true;
				frame.hasSideEffects = true;
				ctx.recordImpureCall(site);
			} else {
				Frame callee = createFrame(resolved.owner, resolved.method, calleeArgs, state.heap.currentAllocationMark());
				state.callStack.push(callee);
				return;
			}
		} else {
			if (resolved != null) {
				ctx.calledMethods.add(new MethodKey(resolved.owner.name, resolved.method.name, resolved.method.desc));
			} else if (!mi.owner.startsWith("java/") && !mi.owner.startsWith("javax/")
					&& !mi.owner.startsWith("sun/") && !mi.owner.startsWith("jdk/")) {
				ctx.calledMethods.add(new MethodKey(mi.owner, mi.name, mi.desc));
			}
			// External or unresolvable call: conservatively treat as impure
			frame.hasSideEffects = true;
			ctx.recordImpureCall(site);
		}

		// External or unresolvable call: push UnknownValue of return type
		Type retType = Type.getReturnType(mi.desc);
		if (retType.getSort() != Type.VOID) {
			String knownType = retType.getSort() == Type.OBJECT ? retType.getInternalName() : null;
			pushProduced(frame, ctx, site, new ColdValue.UnknownValue(ValueKind.fromAsmType(retType), knownType, callProv));
		}
		frame.pc++;
	}

	private boolean maybeTriggerClinit(@Nonnull VmState state, @Nonnull String owner) {
		if (!config.autoRunClinit() || state.heap.isInitialized(owner)) {
			return false;
		}
		state.heap.markInitialized(owner);
		ClassNode ownerNode = resolver.resolve(owner);
		if (ownerNode == null) {
			return false;
		}
		MethodNode clinit = findMethod(ownerNode, "<clinit>", "()V");
		if (clinit == null || clinit.instructions.size() == 0) {
			return false;
		}
		if (state.callStack.size() >= config.maxCallDepth()) {
			return false;
		}
		Frame clinitFrame = createFrame(ownerNode, clinit, List.of(), state.heap.currentAllocationMark());
		state.implicitClinitFrames.add(clinitFrame);
		state.callStack.push(clinitFrame);
		return true;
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

	private void handleTableSwitch(
			@Nonnull VmState state,
			@Nonnull Frame frame,
			@Nonnull InstructionSite site,
			@Nonnull TableSwitchInsnNode ts,
			@Nonnull ColdValue key,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		IntDomain d = IntDomain.fromValue(key);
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
		dispatchSwitchTargets(state, frame, site, feasible, ctx, worklist);
	}

	private void handleLookupSwitch(
			@Nonnull VmState state,
			@Nonnull Frame frame,
			@Nonnull InstructionSite site,
			@Nonnull LookupSwitchInsnNode ls,
			@Nonnull ColdValue key,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		IntDomain d = IntDomain.fromValue(key);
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
			for (int v = d.min(); v <= d.max(); v++) {
				if (d.contains(v) && !matchedKeys.contains(v)) {
					defaultPossible = true;
					break;
				}
			}
		}
		if (defaultPossible || feasible.isEmpty()) {
			feasible.add(ls.dflt);
		}
		dispatchSwitchTargets(state, frame, site, feasible, ctx, worklist);
	}

	private void dispatchSwitchTargets(
			@Nonnull VmState state,
			@Nonnull Frame frame,
			@Nonnull InstructionSite site,
			@Nonnull Set<LabelNode> targets,
			@Nonnull ExecContext ctx,
			@Nonnull ArrayDeque<VmState> worklist
	) {
		for (LabelNode target : targets) {
			ctx.recordSwitchTarget(site, target);
		}
		if (targets.size() == 1) {
			frame.pc = frame.indexOf(targets.iterator().next());
			return;
		}
		int visits = ctx.branchVisits.merge(site, 1, Integer::sum);
		if (visits > config.maxBranchVisits()) {
			ctx.truncatedByBudget = true;
			state.callStack.clear();
			return;
		}
		boolean first = true;
		for (LabelNode target : targets) {
			int targetPc = frame.indexOf(target);
			if (first) {
				frame.pc = targetPc;
				first = false;
			} else if (worklist.size() < MAX_QUEUED_STATES) {
				VmState forked = state.copy();
				forked.callStack.peek().pc = targetPc;
				worklist.add(forked);
			} else {
				ctx.truncatedByBudget = true;
			}
		}
	}

	private boolean dispatchException(@Nonnull Frame frame, @Nonnull ColdValue ex) {
		for (TryCatchBlockNode tcb : frame.method.tryCatchBlocks) {
			int start = frame.indexOf(tcb.start);
			int end = frame.indexOf(tcb.end);
			if (frame.pc >= start && frame.pc < end) {
				frame.stack.clear();
				frame.push(ex);
				frame.pc = frame.indexOf(tcb.handler);
				return true;
			}
		}
		return false;
	}

	@Nullable
	private ResolvedMethod resolveMethod(@Nonnull String owner, @Nonnull String name, @Nonnull String desc) {
		String current = owner;
		int guard = 0;
		while (current != null && guard++ < 32) {
			ClassNode cn = resolver.resolve(current);
			if (cn == null) {
				return null;
			}
			MethodNode mn = findMethod(cn, name, desc);
			if (mn != null) {
				return new ResolvedMethod(cn, mn);
			}
			current = cn.superName;
		}
		return null;
	}

	@Nullable
	private static MethodNode findMethod(@Nonnull ClassNode owner, @Nonnull String name, @Nonnull String desc) {
		for (MethodNode mn : owner.methods) {
			if (mn.name.equals(name) && mn.desc.equals(desc)) {
				return mn;
			}
		}
		return null;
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
		if (index >= 0 && index < frame.locals.length) {
			frame.locals[index] = value;
		}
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
			HeapObject.HeapString hs = heap.newString(s);
			return new ColdValue.ObjectRef(hs.id(), "java/lang/String", p);
		}
		if (cst instanceof Type) {
			return new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/Class", p);
		}
		if (cst instanceof Handle) {
			return new ColdValue.UnknownValue(ValueKind.REFERENCE, "java/lang/invoke/MethodHandle", p);
		}
		if (cst instanceof ConstantDynamic cd) {
			Type t = Type.getType(cd.getDescriptor());
			String knownType = t.getSort() == Type.OBJECT ? t.getInternalName() : null;
			return new ColdValue.UnknownValue(ValueKind.fromAsmType(t), knownType, p);
		}
		return new ColdValue.UnknownValue(ValueKind.REFERENCE, null, p);
	}

	@Nonnull
	private ColdValue evalIntBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site, a.provenance(), b.provenance());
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
	private ColdValue evalLongBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site, a.provenance(), b.provenance());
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
	private ColdValue evalFloatBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site, a.provenance(), b.provenance());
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
	private ColdValue evalDoubleBinary(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site, a.provenance(), b.provenance());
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
	private ColdValue evalConversion(int opcode, @Nonnull ColdValue a, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site, a.provenance());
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
	private ColdValue evalComparison(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b, @Nonnull InstructionSite site) {
		Provenance p = provenanceAt(site, a.provenance(), b.provenance());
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
					: Float.compare(x, y);
			return new ColdValue.ConcreteInt(res, p);
		}
		if ((opcode == Opcodes.DCMPL || opcode == Opcodes.DCMPG)
				&& a instanceof ColdValue.ConcreteDouble da && b instanceof ColdValue.ConcreteDouble db) {
			double x = da.value();
			double y = db.value();
			int res = (Double.isNaN(x) || Double.isNaN(y))
					? (opcode == Opcodes.DCMPG ? 1 : -1)
					: Double.compare(x, y);
			return new ColdValue.ConcreteInt(res, p);
		}
		return new ColdValue.UnknownValue(ValueKind.INT, null, p);
	}

	@Nullable
	private static Boolean evalUnaryJump(int opcode, @Nonnull ColdValue a) {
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
	private static Boolean evalBinaryJump(int opcode, @Nonnull ColdValue a, @Nonnull ColdValue b) {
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

	private record ResolvedMethod(@Nonnull ClassNode owner, @Nonnull MethodNode method) {
	}

	private static final class VmState {
		final Deque<Frame> callStack;
		final ColdHeap heap;
		final Set<Frame> implicitClinitFrames;

		VmState(@Nonnull Deque<Frame> callStack, @Nonnull ColdHeap heap, boolean unused) {
			this.callStack = callStack;
			this.heap = heap;
			this.implicitClinitFrames = new LinkedHashSet<>();
		}

		private VmState(
				@Nonnull Deque<Frame> callStack,
				@Nonnull ColdHeap heap,
				@Nonnull Set<Frame> implicitClinitFrames
		) {
			this.callStack = callStack;
			this.heap = heap;
			this.implicitClinitFrames = implicitClinitFrames;
		}

		@Nonnull
		VmState copy() {
			// ArrayDeque iterates top-to-bottom; rebuild preserving order.
			List<Frame> originals = new ArrayList<>(callStack);
			Deque<Frame> copiedStack = new ArrayDeque<>(originals.size());
			Set<Frame> copiedClinit = new LinkedHashSet<>();
			for (int i = originals.size() - 1; i >= 0; i--) {
				Frame orig = originals.get(i);
				Frame copy = orig.copy();
				copiedStack.push(copy);
				if (implicitClinitFrames.contains(orig)) {
					copiedClinit.add(copy);
				}
			}
			return new VmState(copiedStack, heap.copy(), copiedClinit);
		}
	}

	private final class ExecContext {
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

		void joinReturn(@Nonnull ColdValue value) {
			returnValue = returnValue == null ? value : ColdValue.join(returnValue, value);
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
