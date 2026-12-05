package software.coley.recaf.services.deobfuscation.transform.generic;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.Dependent;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.transform.ClassTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformerContext;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/** Removes empty control-flow paths and shortens chains of unconditional jumps. */
@Dependent
public class EmptyControlFlowRemovingTransformer implements JvmClassTransformer {
	public static final String IDENTIFIER = "peephole.flow.empty";

	@Override
	public void transform(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace,
	                      @Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle bundle,
	                      @Nonnull JvmClassInfo initialClassState) {
		ClassNode node = context.getNode(bundle, initialClassState);
		int majorVersion = node.version & 0xFFFF;
		// Java 6 classes can use stack maps, but ASM cannot recompute them with JSR/RET.
		if (majorVersion == V1_6 && node.methods.stream().anyMatch(AsmInsnUtil::hasLegacySubroutine))
			return;
		boolean dirty = false;
		for (MethodNode method : node.methods) {
			if (majorVersion > V1_5 || !AsmInsnUtil.hasLegacySubroutine(method))
				dirty |= simplify(method);
		}
		if (dirty) {
			context.setRecomputeFrames(initialClassState.getName());
			context.setNode(bundle, initialClassState, node);
		}
	}

	/**
	 * Threads jump chains and removes empty branches. Callers must recompute frames after changes.
	 *
	 * @param method Method to simplify.
	 * @return Whether any control flow changed.
	 */
	public static boolean simplify(@Nonnull MethodNode method) {
		return method.instructions != null && hasBranches(method.instructions) && new MethodFlow(method).simplify();
	}

	private static boolean hasBranches(InsnList instructions) {
		for (AbstractInsnNode insn : instructions)
			if (insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode)
				return true;
		return false;
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedPredecessors() {
		return Set.of(OpaquePredicateFoldingTransformer.class);
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedSuccessors() {
		return Set.of(DeadCodeRemovingTransformer.class, GotoInliningTransformer.class);
	}

	@Nonnull
	@Override
	public String identifier() {
		return IDENTIFIER;
	}

	@Nonnull
	@Override
	public String beforeExample() {
		return """
				if (advance()) {
				} else {
				}
				finish();
				""";
	}

	@Nonnull
	@Override
	public String afterExample() {
		return """
				advance();
				finish();
				""";
	}

	private static final class MethodFlow {
		private final InsnList instructions;
		private final boolean hasHandlers;
		private final Set<LabelNode> entryLabels = new HashSet<>();
		private final Set<AbstractInsnNode> protectedTrampolines;
		private final Set<AbstractInsnNode> replaced = new HashSet<>();
		private final Map<AbstractInsnNode, AbstractInsnNode> overPadding = new IdentityHashMap<>();
		private final Map<AbstractInsnNode, LabelNode> overGotos = new IdentityHashMap<>();
		private final List<Runnable> edits = new ArrayList<>();

		private MethodFlow(MethodNode method) {
			instructions = method.instructions;
			hasHandlers = method.tryCatchBlocks != null && !method.tryCatchBlocks.isEmpty();
			protectedTrampolines = hasHandlers ? protectedTrampolines(method) : Set.of();
			if (hasHandlers) {
				for (TryCatchBlockNode block : method.tryCatchBlocks) {
					entryLabels.add(block.start);
					entryLabels.add(block.end);
					entryLabels.add(block.handler);
				}
			}
			AbstractInsnNode next = null;
			for (AbstractInsnNode insn = instructions.getLast(); insn != null; insn = insn.getPrevious()) {
				if (isPadding(insn) && !protectedTrampolines.contains(insn))
					overPadding.put(insn, next);
				else
					next = insn;
				if (insn instanceof JumpInsnNode jump) {
					entryLabels.add(jump.label);
				} else if (insn instanceof TableSwitchInsnNode table) {
					entryLabels.add(table.dflt);
					entryLabels.addAll(table.labels);
				} else if (insn instanceof LookupSwitchInsnNode lookup) {
					entryLabels.add(lookup.dflt);
					entryLabels.addAll(lookup.labels);
				}
			}
		}

		private static Set<AbstractInsnNode> protectedTrampolines(MethodNode method) {
			InsnList instructions = method.instructions;
			int[] boundaries = new int[instructions.size()];
			for (TryCatchBlockNode block : method.tryCatchBlocks) {
				int start = instructions.indexOf(block.start);
				int end = instructions.indexOf(block.end);
				if (start < 0 || end < start)
					continue;
				boundaries[start]++;
				boundaries[end]--;
			}
			Set<AbstractInsnNode> protectedTrampolines = new HashSet<>();
			int coverage = 0;
			int index = 0;
			for (AbstractInsnNode instruction : instructions) {
				coverage += boundaries[index++];
				int opcode = instruction.getOpcode();
				// Skipping a protected instruction can alter the locals merged into its handler.
				if (coverage > 0 && (opcode == GOTO || opcode == NOP))
					protectedTrampolines.add(instruction);
			}
			return protectedTrampolines;
		}

		private boolean simplify() {
			for (AbstractInsnNode insn : instructions) {
				if (replaced.contains(insn))
					continue;
				if (insn instanceof JumpInsnNode jump) {
					int opcode = jump.getOpcode();
					if (opcode == GOTO) {
						LabelNode target = threadedTarget(jump.label);
						if (!protectedTrampolines.contains(jump) && targetIsNext(jump, target))
							replace(jump, new InsnNode(NOP));
						else
							redirect(jump, target);
					} else if (opcode != JSR) {
						simplifyConditional(jump);
					}
				} else if (insn instanceof TableSwitchInsnNode table) {
					simplifySwitch(table, table.dflt, table.labels);
				} else if (insn instanceof LookupSwitchInsnNode lookup) {
					simplifySwitch(lookup, lookup.dflt, lookup.labels);
				}
			}
			// Plan against the original control-flow graph so every test sees consistent entry points.
			edits.forEach(Runnable::run);
			return !edits.isEmpty();
		}

		private void simplifyConditional(JumpInsnNode jump) {
			AbstractInsnNode taken = continuation(jump.label);
			AbstractInsnNode skipped = continuation(jump.getNext());
			int opcode = jump.getOpcode();
			int operands = opcode >= IF_ICMPEQ && opcode <= IF_ACMPNE ? 2 : 1;
			if (taken != null && taken == skipped) {
				dropBranch(jump, operands, null);
				return;
			}

			AbstractInsnNode producer = previousInput(jump);
			Boolean decision = constantDecision(opcode, producer);
			if (Boolean.FALSE.equals(decision) && taken == producer && skipped != null && skipped != producer) {
				// A bottom-tested empty loop whose sole condition evaluation falls through.
				dropBranch(jump, 1, null);
				return;
			}

			JumpInsnNode trampoline = privateFallthroughGoto(jump);
			if (trampoline != null && targetIsNext(trampoline, jump.label)) {
				if (Boolean.TRUE.equals(decision) && skipped == producer && taken != null && taken != producer) {
					// The condition exits immediately and the only loop-body instruction jumps back to it.
					dropBranch(jump, 1, null);
					replace(trampoline, new InsnNode(NOP));
					return;
				}
				if (instructions.indexOf(trampoline.label) > instructions.indexOf(trampoline)) {
					// Make the nonempty arm fall through and send the inverted branch directly to its target.
					replace(jump, new JumpInsnNode(invert(opcode), threadedTarget(trampoline.label)));
					replace(trampoline, new InsnNode(NOP));
					return;
				}
			}
			redirect(jump, threadedTarget(jump.label));
		}

		private void simplifySwitch(AbstractInsnNode insn, LabelNode defaultLabel, List<LabelNode> labels) {
			LabelNode target = threadedTarget(defaultLabel);
			AbstractInsnNode common = continuation(defaultLabel);
			LabelNode[] targets = new LabelNode[labels.size()];
			int count = 0;
			int first = -1;
			int last = -1;
			boolean changed = target != defaultLabel;
			for (int i = 0; i < labels.size(); i++) {
				LabelNode label = labels.get(i);
				LabelNode destination = threadedTarget(label);
				if (destination == target || (common != null && continuation(label) == common)) {
					targets[i] = target;
				} else {
					targets[i] = destination;
					count++;
					if (first < 0)
						first = i;
					last = i;
				}
				changed |= targets[i] != label;
			}
			if (count == 0) {
				dropBranch(insn, 1, targetIsNext(insn, target) ? null : target);
			} else if (insn instanceof TableSwitchInsnNode table) {
				int span = last - first + 1;
				if (8L + 8L * count < 12L + 4L * span) {
					replace(insn, sparseSwitch(insn, target, targets, count));
				} else if (changed || span < labels.size()) {
					LabelNode[] trimmed = Arrays.copyOfRange(targets, first, last + 1);
					replace(table, new TableSwitchInsnNode(table.min + first, table.min + last, target, trimmed));
				}
			} else if (changed || count < labels.size()) {
				replace(insn, sparseSwitch(insn, target, targets, count));
			}
		}

		private static LookupSwitchInsnNode sparseSwitch(AbstractInsnNode original, LabelNode defaultLabel,
		                                                 LabelNode[] targets, int count) {
			int[] keys = new int[count];
			LabelNode[] labels = new LabelNode[count];
			int entry = 0;
			for (int i = 0; i < targets.length; i++) {
				if (targets[i] != defaultLabel) {
					keys[entry] = original instanceof TableSwitchInsnNode table ? table.min + i
							: ((LookupSwitchInsnNode) original).keys.get(i);
					labels[entry++] = targets[i];
				}
			}
			return new LookupSwitchInsnNode(defaultLabel, keys, labels);
		}

		private void redirect(JumpInsnNode jump, LabelNode target) {
			if (target != jump.label)
				edits.add(() -> jump.label = target);
		}

		private boolean targetIsNext(AbstractInsnNode source, LabelNode target) {
			// Falling through previously skipped instructions can change the locals merged at a handler.
			AbstractInsnNode next = hasHandlers ? AsmInsnUtil.getNextInsn(source) : firstOperation(source.getNext());
			AbstractInsnNode destination = hasHandlers ? AsmInsnUtil.getNextInsn(target) : firstOperation(target);
			return next != null && next == destination;
		}

		private void dropBranch(AbstractInsnNode branch, int inputs, @Nullable LabelNode destination) {
			AbstractInsnNode cursor = branch;
			int remaining = inputs;
			while (remaining > 0) {
				AbstractInsnNode producer = previousInput(cursor);
				if (producer == null)
					break;
				replace(producer, new InsnNode(NOP));
				cursor = producer;
				remaining--;
			}
			// Discard operands whose producers may be reached through another edge or may have effects.
			int discard = remaining == 2 ? POP2 : remaining == 1 ? POP : NOP;
			if (destination == null) {
				replace(branch, new InsnNode(discard));
			} else {
				if (remaining > 0)
					edits.add(() -> instructions.insertBefore(branch, new InsnNode(discard)));
				replace(branch, new JumpInsnNode(GOTO, destination));
			}
		}

		@Nullable
		private AbstractInsnNode previousInput(AbstractInsnNode consumer) {
			for (AbstractInsnNode insn = consumer.getPrevious(); insn != null; insn = insn.getPrevious()) {
				if (entryLabels.contains(insn))
					break;
				if (!isPadding(insn)) {
					int opcode = insn.getOpcode();
					return opcode == ILOAD || opcode == ALOAD || opcode == ACONST_NULL || AsmInsnUtil.isConstIntValue(insn) ? insn : null;
				}
			}
			return null;
		}

		@Nullable
		private JumpInsnNode privateFallthroughGoto(JumpInsnNode branch) {
			for (AbstractInsnNode insn = branch.getNext(); insn != null; insn = insn.getNext()) {
				if (entryLabels.contains(insn))
					break;
				if (protectedTrampolines.contains(insn))
					break;
				if (!isPadding(insn))
					return insn.getOpcode() == GOTO ? (JumpInsnNode) insn : null;
			}
			return null;
		}

		@Nullable
		private AbstractInsnNode firstOperation(@Nullable AbstractInsnNode node) {
			return overPadding.getOrDefault(node, node);
		}

		@Nullable
		private AbstractInsnNode continuation(@Nullable AbstractInsnNode start) {
			AbstractInsnNode operation = firstOperation(start);
			if (canThread(operation)) {
				LabelNode target = resolve((JumpInsnNode) operation);
				return target == null ? null : firstOperation(target);
			}
			return operation;
		}

		private LabelNode threadedTarget(LabelNode label) {
			AbstractInsnNode operation = firstOperation(label);
			if (canThread(operation)) {
				LabelNode target = resolve((JumpInsnNode) operation);
				if (target != null)
					return target;
			}
			return label;
		}

		private boolean canThread(@Nullable AbstractInsnNode operation) {
			return operation != null && operation.getOpcode() == GOTO && !protectedTrampolines.contains(operation);
		}

		@Nullable
		private LabelNode resolve(JumpInsnNode jump) {
			if (overGotos.containsKey(jump))
				return overGotos.get(jump);
			List<AbstractInsnNode> path = new ArrayList<>();
			AbstractInsnNode operation = jump;
			LabelNode target;
			do {
				path.add(operation);
				overGotos.put(operation, null); // Revisiting this path means it enters a cycle.
				target = ((JumpInsnNode) operation).label;
				operation = firstOperation(target);
			} while (canThread(operation) && !overGotos.containsKey(operation));

			if (canThread(operation))
				target = overGotos.get(operation);
			else if (operation == null)
				target = null;
			for (AbstractInsnNode step : path)
				overGotos.put(step, target);
			return target;
		}

		private void replace(AbstractInsnNode original, AbstractInsnNode replacement) {
			replaced.add(original);
			edits.add(() -> instructions.set(original, replacement));
		}
	}

	private static boolean isPadding(AbstractInsnNode node) {
		return node.getOpcode() == NOP || AsmInsnUtil.isMetaData(node);
	}

	@Nullable
	private static Boolean constantDecision(int opcode, @Nullable AbstractInsnNode producer) {
		if (producer == null)
			return null;
		if (producer.getOpcode() == ACONST_NULL)
			return switch (opcode) {
				case IFNULL -> true;
				case IFNONNULL -> false;
				default -> null;
			};
		if (AsmInsnUtil.getNumericLiteral(producer) instanceof Integer value)
			return switch (opcode) {
				case IFEQ -> value == 0;
				case IFNE -> value != 0;
				case IFLT -> value < 0;
				case IFGE -> value >= 0;
				case IFGT -> value > 0;
				case IFLE -> value <= 0;
				default -> null;
			};
		return null;
	}

	private static int invert(int opcode) {
		return switch (opcode) {
			case IFEQ -> IFNE;
			case IFNE -> IFEQ;
			case IFLT -> IFGE;
			case IFGE -> IFLT;
			case IFGT -> IFLE;
			case IFLE -> IFGT;
			case IF_ICMPEQ -> IF_ICMPNE;
			case IF_ICMPNE -> IF_ICMPEQ;
			case IF_ICMPLT -> IF_ICMPGE;
			case IF_ICMPGE -> IF_ICMPLT;
			case IF_ICMPGT -> IF_ICMPLE;
			case IF_ICMPLE -> IF_ICMPGT;
			case IF_ACMPEQ -> IF_ACMPNE;
			case IF_ACMPNE -> IF_ACMPEQ;
			case IFNULL -> IFNONNULL;
			case IFNONNULL -> IFNULL;
			default -> throw new IllegalArgumentException("Unsupported conditional opcode: " + opcode);
		};
	}
}
