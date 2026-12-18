package software.coley.recaf.services.deobfuscation.transform.generic;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;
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
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.services.inheritance.InheritanceGraph;
import software.coley.recaf.services.inheritance.InheritanceGraphService;
import software.coley.recaf.services.transform.ClassTransformer;
import software.coley.recaf.services.transform.JvmClassTransformer;
import software.coley.recaf.services.transform.JvmTransformerContext;
import software.coley.recaf.services.transform.TransformationException;
import software.coley.recaf.util.AsmInsnUtil;
import software.coley.recaf.util.analysis.ReInterpreter;
import software.coley.recaf.util.analysis.value.IntValue;
import software.coley.recaf.util.analysis.value.ReValue;
import software.coley.recaf.workspace.model.Workspace;
import software.coley.recaf.workspace.model.bundle.JvmClassBundle;
import software.coley.recaf.workspace.model.resource.WorkspaceResource;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.objectweb.asm.Opcodes.*;

/** Specializes incoming edges of integer dispatchers before their stack and local values merge. */
@Dependent
public class DispatcherInliningTransformer implements JvmClassTransformer {
	public static final String IDENTIFIER = "peephole.flow.dispatcher";
	private static final int MAX_SELECTOR_OPERATIONS = 32;
	private static final int MAX_INSTRUCTIONS = 30_000;
	private static final long MAX_FRAME_SLOTS = 8_000_000;

	private final InheritanceGraphService graphService;
	private InheritanceGraph graph;

	@Inject
	public DispatcherInliningTransformer(@Nonnull InheritanceGraphService graphService) {
		this.graphService = graphService;
	}

	@Override
	public void setup(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace) {
		graph = graphService.getOrCreateInheritanceGraph(workspace);
	}

	@Override
	public void transform(@Nonnull JvmTransformerContext context, @Nonnull Workspace workspace,
	                      @Nonnull WorkspaceResource resource, @Nonnull JvmClassBundle bundle,
	                      @Nonnull JvmClassInfo initialClassState) throws TransformationException {
		ClassNode node = context.getNode(bundle, initialClassState);
		if ((node.version & 0xffff) == V1_6 && node.methods.stream().anyMatch(AsmInsnUtil::hasLegacySubroutine))
			return;
		boolean changed = false;
		for (MethodNode method : node.methods) {
			if (inlineDispatchers(node.name, method, () -> context.newInterpreter(graph))) {
				context.pruneDeadCode(node, method);
				changed = true;
			}
		}
		if (changed) {
			context.setRecomputeFrames(node.name);
			context.setNode(bundle, initialClassState, node);
		}
	}

	/**
	 * Redirects incoming dispatcher edges whose integer selector can be proven.
	 * Callers are responsible for pruning unreachable code and recomputing frames after changes.
	 *
	 * @param owner Internal name of the declaring class.
	 * @param method Method to simplify.
	 * @param interpreterSupplier Interpreter, created only when a candidate edge needs analysis.
	 * @return Whether any edges were redirected.
	 */
	public static boolean inlineDispatchers(@Nonnull String owner, @Nonnull MethodNode method,
	                                        @Nonnull Supplier<ReInterpreter> interpreterSupplier) {
		int size = method.instructions.size();
		if (size == 0 || size > MAX_INSTRUCTIONS ||
				size * (method.maxLocals + (long) method.maxStack) > MAX_FRAME_SLOTS ||
				!hasSwitch(method) || AsmInsnUtil.hasLegacySubroutine(method))
			return false;
		DispatchPaths paths = new DispatchPaths(method);
		List<Edge> edges = paths.findEdges();
		if (edges.isEmpty())
			return false;

		ReInterpreter interpreter = interpreterSupplier.get();
		List<Transition> transitions;
		try {
			// Include every structural predecessor, even paths through opaque conditions.
			Frame<ReValue>[] frames = new Analyzer<>(interpreter).analyze(owner, method);
			transitions = resolve(method, edges, frames, interpreter, paths);
		} catch (AnalyzerException ex) {
			return false;
		}
		for (Transition transition : transitions)
			transition.apply(method.instructions);
		return !transitions.isEmpty();
	}

	private static boolean hasSwitch(MethodNode method) {
		for (AbstractInsnNode insn : method.instructions)
			if (isSwitch(insn))
				return true;
		return false;
	}

	private static boolean isSwitch(@Nullable AbstractInsnNode insn) {
		return insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode;
	}

	private static List<Transition> resolve(MethodNode method, List<Edge> edges, Frame<ReValue>[] frames,
	                                        ReInterpreter interpreter, DispatchPaths paths) throws AnalyzerException {
		List<Transition> transitions = new ArrayList<>();
		Frame<ReValue> outgoing = new Frame<>(method.maxLocals, method.maxStack);
		for (Edge edge : edges) {
			Frame<ReValue> input = frames[method.instructions.indexOf(edge.source())];
			if (input == null)
				continue;
			outgoing.init(input);
			outgoing.execute(edge.source(), interpreter);
			for (AbstractInsnNode operation : edge.path().operations())
				outgoing.execute(operation, interpreter);
			if (outgoing.getStackSize() == 0 ||
					!(outgoing.getStack(outgoing.getStackSize() - 1) instanceof IntValue value) || !value.hasKnownValue())
				continue;

			LabelNode target = switchDestination(edge.path().dispatch(), value.value().getAsInt());
			// A local dispatcher case can lead back to the same selector without changing any state.
			// Redirecting that edge there again would keep adding jumps on every pass.
			if (!edge.path().consumesInput() && edge.path().entry() == paths.firstOperation(target))
				continue;
			transitions.add(new Transition(edge, target));
		}
		return transitions;
	}

	private static LabelNode switchDestination(AbstractInsnNode instruction, int state) {
		if (instruction instanceof TableSwitchInsnNode table)
			return state < table.min || state > table.max ? table.dflt : table.labels.get(state - table.min);
		LookupSwitchInsnNode lookup = (LookupSwitchInsnNode) instruction;
		int index = Collections.binarySearch(lookup.keys, state);
		return index < 0 ? lookup.dflt : lookup.labels.get(index);
	}

	private static BitSet protectedInstructions(MethodNode method) {
		BitSet protectedInstructions = new BitSet();
		if (method.tryCatchBlocks.isEmpty())
			return protectedInstructions;
		InsnList instructions = method.instructions;
		int[] boundaries = new int[instructions.size()];
		for (TryCatchBlockNode block : method.tryCatchBlocks) {
			int start = instructions.indexOf(block.start);
			int end = instructions.indexOf(block.end);
			if (start >= 0 && end > start) {
				boundaries[start]++;
				boundaries[end]--;
			}
		}
		int coverage = 0;
		for (int i = 0; i < boundaries.length; i++) {
			coverage += boundaries[i];
			if (coverage > 0)
				protectedInstructions.set(i);
		}
		return protectedInstructions;
	}

	private static boolean isSelectorOperation(AbstractInsnNode insn) {
		return switch (insn.getOpcode()) {
			case ILOAD, IADD, ISUB, IMUL, INEG, ISHL, ISHR, IUSHR, IAND, IOR, IXOR, I2B, I2C, I2S -> true;
			default -> AsmInsnUtil.isConstIntValue(insn);
		};
	}

	private static final class DispatchPaths {
		private final InsnList instructions;
		private final BitSet protectedInstructions;
		private final Map<AbstractInsnNode, AbstractInsnNode> firstOperations = new IdentityHashMap<>();
		private final Map<AbstractInsnNode, DispatchPath> paths = new IdentityHashMap<>();
		private final List<AbstractInsnNode> chain = new ArrayList<>();

		private DispatchPaths(MethodNode method) {
			instructions = method.instructions;
			protectedInstructions = protectedInstructions(method);
			// javac routes each successful equals test to a second switch on the case index.
			// Bypassing it makes decompilers emit hash buckets instead of string labels.
			for (var insn : instructions) {
				if (!(insn instanceof LookupSwitchInsnNode hash) || !StringSwitchPass.isStringHashSwitch(hash))
					continue;
				var index = AsmInsnUtil.getNextFollowGoto(hash.dflt);
				if (index != null && index.getOpcode() == ILOAD) {
					var cases = AsmInsnUtil.getNextFollowGoto(index);
					if (isSwitch(cases))
						protectedInstructions.set(instructions.indexOf(cases));
				}
			}
		}

		private List<Edge> findEdges() {
			List<Edge> edges = new ArrayList<>();
			for (AbstractInsnNode source : instructions) {
				int opcode = source.getOpcode();
				if (opcode < 0 || opcode == NOP || isProtected(source))
					continue;
				if (source instanceof JumpInsnNode jump)
					addEdge(edges, source, jump.label, true);
				AbstractInsnNode next = source.getNext();
				if (!AsmInsnUtil.isTerminalOrAlwaysTakeFlowControl(opcode) &&
						(next instanceof LabelNode || isSwitch(next) || opcode == ISTORE || opcode == IINC))
					addEdge(edges, source, next, false);
			}
			return edges;
		}

		private void addEdge(List<Edge> edges, AbstractInsnNode source, AbstractInsnNode start, boolean taken) {
			AbstractInsnNode entry = firstOperation(start);
			if (entry == null)
				return;
			if (!paths.containsKey(entry))
				paths.put(entry, readPath(entry));
			DispatchPath path = paths.get(entry);
			// A conditional taken edge can be retargeted directly when it needs the same stack and locals.
			if (path != null && (!taken || source.getOpcode() == GOTO || !path.consumesInput()))
				edges.add(new Edge(source, taken, path));
		}

		private boolean isProtected(AbstractInsnNode insn) {
			int index = instructions.indexOf(insn);
			return index < 0 || protectedInstructions.get(index);
		}

		@Nullable
		private AbstractInsnNode firstOperation(@Nullable AbstractInsnNode start) {
			AbstractInsnNode current = start;
			chain.clear();
			while (current != null && !firstOperations.containsKey(current)) {
				int opcode = current.getOpcode();
				if (opcode >= 0 && isProtected(current)) {
					current = null;
					break;
				}
				if (opcode >= 0 && opcode != NOP && opcode != GOTO)
					break;
				// A cached null also marks GOTO cycles and paths through protected bytecode.
				firstOperations.put(current, null);
				chain.add(current);
				current = opcode == GOTO ? ((JumpInsnNode) current).label : current.getNext();
			}
			AbstractInsnNode result = firstOperations.getOrDefault(current, current);
			for (AbstractInsnNode step : chain)
				firstOperations.put(step, result);
			return result;
		}

		@Nullable
		private DispatchPath readPath(AbstractInsnNode entry) {
			AbstractInsnNode current = entry;
			List<AbstractInsnNode> operations = new ArrayList<>();
			int depth = 0;
			int required = 0;
			while (current != null && !isSwitch(current)) {
				// A shared ISTORE can be reproduced at the incoming edge. All other bypassed
				// instructions must be side-effect-free, nonthrowing integer selector operations.
				if (operations.size() == MAX_SELECTOR_OPERATIONS ||
						!(isSelectorOperation(current) || (current == entry && current.getOpcode() == ISTORE)))
					return null;
				depth -= AsmInsnUtil.getSizeConsumed(current);
				required = Math.max(required, -depth);
				if (required > 1)
					return null;
				depth += AsmInsnUtil.getSizeProduced(current);
				operations.add(current);
				current = firstOperation(current.getNext());
			}
			if (current == null)
				return null;
			// The selector and, optionally, one incoming int are the only stack values used.
			required = Math.max(required, 1 - depth);
			if (required > 1 || depth - 1 != -required)
				return null;
			return new DispatchPath(entry, current, operations, required == 1);
		}
	}

	private record DispatchPath(AbstractInsnNode entry, AbstractInsnNode dispatch,
	                            List<AbstractInsnNode> operations, boolean consumesInput) {}

	private record Edge(AbstractInsnNode source, boolean taken, DispatchPath path) {}

	private record Transition(Edge edge, LabelNode target) {
		private void apply(InsnList instructions) {
			AbstractInsnNode source = edge.source();
			DispatchPath path = edge.path();
			InsnList patch = new InsnList();
			if (path.entry().getOpcode() == ISTORE)
				patch.add(new VarInsnNode(ISTORE, ((VarInsnNode) path.entry()).var));
			else if (path.consumesInput())
				patch.add(new InsnNode(POP));
			if (edge.taken()) {
				JumpInsnNode jump = (JumpInsnNode) source;
				instructions.insertBefore(jump, patch);
				jump.label = target;
			} else {
				patch.add(new JumpInsnNode(GOTO, target));
				instructions.insert(source, patch);
			}
		}
	}

	@Nonnull
	@Override
	public String identifier() {
		return IDENTIFIER;
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedPredecessors() {
		return Set.of(OpaqueConstantFoldingTransformer.class);
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> dependencies() {
		return Set.of(DeadCodeRemovingTransformer.class);
	}

	@Nonnull
	@Override
	public Set<Class<? extends ClassTransformer>> recommendedSuccessors() {
		return Set.of(OpaquePredicateFoldingTransformer.class,
				GotoInliningTransformer.class, VariableFoldingTransformer.class);
	}

	@Override
	public String beforeExample() {
		return "int state = 123; while (true) { switch (state ^ 1) { case 122: state = 321; break; case 320: work(); return; } }";
	}

	@Override
	public String afterExample() {
		return "work(); return;";
	}
}
