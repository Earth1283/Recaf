package software.coley.recaf.services.analysis.plugin.semantic;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.heap.FieldKey;
import software.coley.coldspot.heap.HeapObject;
import software.coley.coldspot.value.ColdValue;
import software.coley.coldspot.value.InstructionSite;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.ColdSpotVm;
import software.coley.coldspot.vm.ExecutionResult;
import software.coley.recaf.info.JvmClassInfo;
import software.coley.recaf.path.ClassPathNode;
import software.coley.recaf.workspace.model.Workspace;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Lazily resolves obfuscated string arguments and constant returns during {@link PluginIndexer} scanning
 * by running ColdSpot partial evaluation on demand.
 */
final class ColdSpotStringResolver {
	private static final int MAX_METHODS_ANALYZED = 256;
	private static final int MAX_METHOD_INSNS = 2_000;
	private static final long MAX_TOTAL_NANOS = TimeUnit.MILLISECONDS.toNanos(1_500);
	private static final ColdConfig CONFIG = new ColdConfig(15_000, 12, 128, true);

	private final ColdSpotVm vm;
	private final Map<MethodNode, Optional<ExecutionResult>> cache = new IdentityHashMap<>();
	private final long startNanos = System.nanoTime();

	ColdSpotStringResolver(@Nonnull Workspace workspace, @Nonnull Map<String, ClassNode> classes) {
		Map<String, Optional<ClassNode>> workspaceNodes = new HashMap<>();
		ClassResolver resolver = internalName -> {
			ClassNode direct = classes.get(internalName);
			if (direct != null)
				return direct;
			return workspaceNodes.computeIfAbsent(internalName, name -> {
				ClassPathNode path = workspace.findClass(name);
				if (path != null && path.getValue() instanceof JvmClassInfo jvm) {
					ClassNode node = new ClassNode();
					jvm.getClassReader().accept(node, ClassReader.SKIP_FRAMES);
					return Optional.of(node);
				}
				return Optional.empty();
			}).orElse(null);
		};
		this.vm = ColdSpotVm.forOptimization(resolver, CONFIG);
	}

	@Nullable
	String resolveString(@Nonnull ClassNode owner, @Nonnull MethodNode method, @Nonnull AbstractInsnNode origin) {
		ExecutionResult result = analyze(owner, method);
		if (result == null)
			return null;
		int idx = method.instructions.indexOf(origin);
		if (idx >= 0) {
			String produced = result.constantStringAt(new InstructionSite(owner.name, method.name, method.desc, idx));
			if (produced != null)
				return produced;
		}
		if (origin instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC) {
			ColdValue value = result.finalHeap().getStaticField(new FieldKey(field.owner, field.name, field.desc));
			return extractString(result, value);
		}
		return null;
	}

	@Nullable
	String resolveConstantReturn(@Nonnull ClassNode owner, @Nonnull MethodNode method) {
		ExecutionResult result = analyze(owner, method);
		if (result == null)
			return null;
		return extractString(result, result.returnValue());
	}

	@Nullable
	private ExecutionResult analyze(@Nonnull ClassNode owner, @Nonnull MethodNode method) {
		Optional<ExecutionResult> cached = cache.get(method);
		if (cached != null)
			return cached.orElse(null);
		if (cache.size() >= MAX_METHODS_ANALYZED
				|| System.nanoTime() - startNanos > MAX_TOTAL_NANOS
				|| method.instructions == null
				|| method.instructions.size() == 0
				|| method.instructions.size() > MAX_METHOD_INSNS) {
			cache.put(method, Optional.empty());
			return null;
		}
		try {
			ExecutionResult result = vm.analyzeMethod(owner, method);
			if (result.truncatedByBudget()) {
				cache.put(method, Optional.empty());
				return null;
			}
			cache.put(method, Optional.of(result));
			return result;
		} catch (Throwable ignored) {
			cache.put(method, Optional.empty());
			return null;
		}
	}

	@Nullable
	private static String extractString(@Nonnull ExecutionResult result, @Nullable ColdValue value) {
		if (value instanceof ColdValue.ObjectRef ref
				&& result.finalHeap().getObject(ref.heapId()) instanceof HeapObject.HeapString str) {
			return str.value();
		}
		return null;
	}
}
