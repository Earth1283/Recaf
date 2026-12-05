package software.coley.recaf.services.deobfuscation.transform.generic;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.Dependent;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.transform.ClassTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformerContext;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.analysis.ReInterpreter;
import software.coley.recaf.util.analysis.value.IntValue;
import software.coley.recaf.util.analysis.value.ObjectValue;
import software.coley.recaf.util.analysis.value.ReValue;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;
import static software.coley.recaf.util.AsmInsnUtil.hasLegacySubroutine;
import static software.coley.recaf.util.AsmInsnUtil.isSwitchEffectiveGoto;

/**
 * A transformer that folds opaque predicates into single-path control flows.
 *
 * @author Matt Coley
 */
@Dependent
public class OpaquePredicateFoldingTransformer implements JvmClassTransformer {
	public static final String IDENTIFIER = "peephole.flow.predicate";

	@Override
	public void transform(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace,
	                      @Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle bundle,
	                      @Nonnull JvmClassInfo initialClassState) throws TransformationException {
		boolean dirty = false;
		ClassNode node = context.getNode(bundle, initialClassState);
		for (MethodNode method : node.methods) {
			if (method.instructions == null || ((node.version & 0xFFFF) <= V1_6 && hasLegacySubroutine(method)))
				continue;

			while (foldPredicates(node, method)) {
				context.pruneDeadCode(node, method);
				dirty = true;
			}
		}
		if (dirty) {
			context.setRecomputeFrames(initialClassState.getName());
			context.setNode(bundle, initialClassState, node);
		}
	}

	private static boolean hasPredicate(InsnList instructions) {
		for (AbstractInsnNode instruction : instructions)
			if (operandCount(instruction.getOpcode()) != 0)
				return true;
		return false;
	}

	/**
	 * Folds proven conditional jumps and switches. Callers must prune unreachable code and recompute frames.
	 *
	 * @param owner Declaring class.
	 * @param method Method to simplify.
	 * @return Whether any predicates were folded.
	 */
	public static boolean foldPredicates(@Nonnull ClassNode owner, @Nonnull MethodNode method) {
		if (!hasPredicate(method.instructions))
			return false;
		Set<LabelNode> boundaries = new HashSet<>();
		for (TryCatchBlockNode block : method.tryCatchBlocks) {
			boundaries.add(block.start);
			boundaries.add(block.end);
			boundaries.add(block.handler);
		}
		AbstractInsnNode[] instructions = method.instructions.toArray();
		for (AbstractInsnNode instruction : instructions) {
			switch (instruction) {
				case JumpInsnNode jump -> boundaries.add(jump.label);
				case TableSwitchInsnNode table -> {
					boundaries.add(table.dflt);
					boundaries.addAll(table.labels);
				}
				case LookupSwitchInsnNode lookup -> {
					boundaries.add(lookup.dflt);
					boundaries.addAll(lookup.labels);
				}
				default -> {}
			}
		}

		List<Fold> folds = new ArrayList<>();
		Frame<ReValue>[] frames = null;
		boolean analyzed = false;
		for (int i = 0; i < instructions.length; i++) {
			AbstractInsnNode instruction = instructions[i];
			int operands = operandCount(instruction.getOpcode());
			if (operands == 0)
				continue;
			AbstractInsnNode top = previousInput(instruction, boundaries);
			AbstractInsnNode lower = operands == 2 && top != null ? previousInput(top, boundaries) : null;
			if (instruction instanceof TableSwitchInsnNode table && isSwitchEffectiveGoto(table)) {
				folds.add(new Fold(instruction, table.dflt, operands, top, lower));
			} else if (instruction instanceof LookupSwitchInsnNode lookup && isSwitchEffectiveGoto(lookup)) {
				folds.add(new Fold(instruction, lookup.dflt, operands, top, lower));
			} else if (instruction instanceof JumpInsnNode jump && operands == 2 && sameInput(top, lower)) {
				boolean taken = switch (jump.getOpcode()) {
					case IF_ICMPEQ, IF_ICMPGE, IF_ICMPLE, IF_ACMPEQ -> true;
					default -> false;
				};
				folds.add(new Fold(jump, taken ? jump.label : null, operands, top, lower));
			} else {
				if (!analyzed) {
					analyzed = true;
					frames = analyze(owner, method);
				}
				Frame<ReValue> frame = frames == null ? null : frames[i];
				if (frame != null && frame.getStackSize() >= operands) {
					Fold fold = decide(instruction, operands, top, lower, frame);
					if (fold != null)
						folds.add(fold);
				}
			}
		}

		// A fold only removes edges and keeps the stack state on every surviving edge.
		// Apply all decisions from this analysis together, then prune dead code once.
		for (Fold fold : folds)
			fold.apply(method.instructions);
		return !folds.isEmpty();
	}

	@Nullable
	private static Frame<ReValue>[] analyze(ClassNode owner, MethodNode method) {
		// Use conservative reference merges and avoid host-dependent JDK lookups.
		ReInterpreter interpreter = new ReInterpreter(null);
		try {
			// Include every input edge before deciding which branches are provably redundant.
			return new Analyzer<>(interpreter).analyze(owner.name, method);
		} catch (AnalyzerException | RuntimeException ignored) {
			return null;
		}
	}

	@Nullable
	private static Fold decide(AbstractInsnNode instruction, int operands, @Nullable AbstractInsnNode top,
	                           @Nullable AbstractInsnNode lower, Frame<ReValue> frame) {
		int size = frame.getStackSize();
		ReValue right = frame.getStack(size - 1);
		if (instruction instanceof JumpInsnNode jump) {
			ReValue left = operands == 2 ? frame.getStack(size - 2) : IntValue.VAL_0;
			Boolean taken = branchDecision(jump.getOpcode(), left, right);
			return taken == null ? null : new Fold(jump, taken ? jump.label : null, operands, top, lower);
		}
		if (right instanceof IntValue value && value.value().isPresent()) {
			int key = value.value().getAsInt();
			LabelNode target;
			if (instruction instanceof TableSwitchInsnNode table) {
				target = key >= table.min && key <= table.max ? table.labels.get(key - table.min) : table.dflt;
			} else {
				LookupSwitchInsnNode lookup = (LookupSwitchInsnNode) instruction;
				int index = Collections.binarySearch(lookup.keys, key);
				target = index < 0 ? lookup.dflt : lookup.labels.get(index);
			}
			return new Fold(instruction, target, operands, top, lower);
		}
		return null;
	}

	@Nullable
	private static Boolean branchDecision(int opcode, ReValue left, ReValue right) {
		if (right instanceof ObjectValue reference) {
			if (opcode == IFNULL || opcode == IFNONNULL) {
				if (!reference.isNull() && !reference.isNotNull())
					return null;
				return opcode == IFNULL ? reference.isNull() : reference.isNotNull();
			}
			if (left instanceof ObjectValue other && (opcode == IF_ACMPEQ || opcode == IF_ACMPNE)) {
				if (reference.isNull() && other.isNull())
					return opcode == IF_ACMPEQ;
				if ((reference.isNull() && other.isNotNull()) || (reference.isNotNull() && other.isNull()))
					return opcode == IF_ACMPNE;
			}
			return null;
		}
		if (!(right instanceof IntValue b) || !(left instanceof IntValue a)
				|| a.value().isEmpty() || b.value().isEmpty())
			return null;
		int l = a.value().getAsInt();
		int r = b.value().getAsInt();
		return switch (opcode) {
			case IFEQ, IF_ICMPEQ -> l == r;
			case IFNE, IF_ICMPNE -> l != r;
			case IFLT -> r < 0;
			case IFGE -> r >= 0;
			case IFGT -> r > 0;
			case IFLE -> r <= 0;
			case IF_ICMPLT -> l < r;
			case IF_ICMPGE -> l >= r;
			case IF_ICMPGT -> l > r;
			case IF_ICMPLE -> l <= r;
			default -> null;
		};
	}

	private static int operandCount(int opcode) {
		if (opcode >= IF_ICMPEQ && opcode <= IF_ACMPNE)
			return 2;
		if ((opcode >= IFEQ && opcode <= IFLE) || opcode == IFNULL || opcode == IFNONNULL
				|| opcode == TABLESWITCH || opcode == LOOKUPSWITCH)
			return 1;
		return 0;
	}

	@Nullable
	private static AbstractInsnNode previousInput(AbstractInsnNode consumer, Set<LabelNode> boundaries) {
		for (AbstractInsnNode previous = consumer.getPrevious(); previous != null; previous = previous.getPrevious()) {
			if (previous instanceof LabelNode label && boundaries.contains(label))
				break;
			if (!AsmInsnUtil.isMetaData(previous))
				return previous;
		}
		return null;
	}

	private static boolean sameInput(@Nullable AbstractInsnNode top, @Nullable AbstractInsnNode lower) {
		return top != null && (top.getOpcode() == DUP
				|| (top instanceof VarInsnNode a && lower instanceof VarInsnNode b
				&& (a.getOpcode() == ILOAD || a.getOpcode() == ALOAD) && a.getOpcode() == b.getOpcode() && a.var == b.var));
	}

	private static boolean removableInput(@Nullable AbstractInsnNode instruction) {
		if (instruction == null)
			return false;
		int opcode = instruction.getOpcode();
		return opcode == ILOAD || opcode == ALOAD || opcode == ACONST_NULL || opcode == DUP
				|| AsmInsnUtil.isConstIntValue(instruction)
				|| (instruction instanceof LdcInsnNode ldc && ldc.cst instanceof String);
	}

	private record Fold(AbstractInsnNode branch, @Nullable LabelNode target, int operands,
	                    @Nullable AbstractInsnNode top, @Nullable AbstractInsnNode lower) {
		void apply(InsnList instructions) {
			int remaining = operands;
			if (remaining == 2 && top != null && top.getOpcode() == DUP2) {
				// Both inputs are the copies made by DUP2.
				instructions.set(top, new InsnNode(NOP));
				remaining = 0;
			} else if (removableInput(top)) {
				instructions.set(top, new InsnNode(NOP));
				remaining--;
				if (remaining == 1 && removableInput(lower)) {
					instructions.set(lower, new InsnNode(NOP));
					remaining--;
				}
			}
			// Preserve evaluation of producers such as calls, array creation and resolving LDCs.
			int discard = remaining == 2 ? POP2 : remaining == 1 ? POP : NOP;
			if (target == null) {
				instructions.set(branch, new InsnNode(discard));
			} else {
				if (remaining > 0)
					instructions.insertBefore(branch, new InsnNode(discard));
				instructions.set(branch, new JumpInsnNode(GOTO, target));
			}
		}
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedPredecessors() {
		return Set.of(
				// Folding opaque constants like "1 + 1" into "2"
				OpaqueConstantFoldingTransformer.class,
				// Folding static constants into inline-usages (some obfuscators use fields to store opaque flow values)
				StaticValueInliningTransformer.class,
				// Folding constant values stored in variables
				VariableFoldingTransformer.class
		);
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> dependencies() {
		return Collections.singleton(DeadCodeRemovingTransformer.class);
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
				if (1 + 1 == 2) {
					System.out.println("Real code");
				} else {
					// This path will never be taken, but the obfuscator made it look like it could be
					// by making the condition a little more complex than a stupid '1 + 1 == 2' or 'if (true)' check.
					System.out.println("Dead code");
				}
				""";
	}

	@Nonnull
	@Override
	public String afterExample() {
		return """
				// The always-taken conditional becomes a 'goto' which decompilers can generally handle and clean up.
				System.out.println("Real code");
				""";
	}
}
