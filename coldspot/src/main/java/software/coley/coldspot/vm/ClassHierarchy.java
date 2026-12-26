package software.coley.coldspot.vm;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Symbolic resolution over class files. No application classes are defined on the host.
 * A missing ancestor makes a negative type test inconclusive.
 */
public final class ClassHierarchy {
	private static final int MAX_ANCESTORS = 1024;
	private final ClassResolver resolver;
	private final Map<String, Optional<Header>> platform = new HashMap<>();

	public ClassHierarchy(@Nonnull ClassResolver resolver) {
		this.resolver = resolver;
	}

	/** @return Whether a value of the exact type {@code from} is assignable to {@code to}, or null if unknown. */
	@Nullable
	public Boolean isAssignable(@Nonnull String from, @Nonnull String to) {
		while (from.startsWith("[") && to.startsWith("[")) {
			Type left = Type.getType(from.substring(1));
			Type right = Type.getType(to.substring(1));
			if (left.getSort() < Type.ARRAY || right.getSort() < Type.ARRAY) return left.equals(right);
			from = left.getInternalName();
			to = right.getInternalName();
		}
		if (from.equals(to) || to.equals("java/lang/Object")) return true;
		if (from.startsWith("[")) return to.equals("java/lang/Cloneable") || to.equals("java/io/Serializable");
		if (to.startsWith("[")) return false;

		ArrayDeque<String> work = new ArrayDeque<>();
		Set<String> seen = new HashSet<>();
		work.add(from);
		boolean missing = false;
		while (!work.isEmpty()) {
			String name = work.remove();
			if (to.equals(name)) return true;
			if ("java/lang/Object".equals(name) || !seen.add(name)) continue;
			if (seen.size() > MAX_ANCESTORS) return null;
			Header header = header(name);
			if (header == null) {
				missing = true;
				continue;
			}
			if (header.parent != null) work.add(header.parent);
			work.addAll(header.interfaces);
		}
		return missing ? null : Boolean.FALSE;
	}

	@Nullable
	private Header header(String name) {
		ClassNode cn = resolver.resolve(name);
		if (cn != null) return new Header(cn.superName, cn.interfaces);
		if (!name.startsWith("java/") || name.contains(".") || name.indexOf('\\') >= 0) return null;
		return platform.computeIfAbsent(name, ClassHierarchy::platformHeader).orElse(null);
	}

	private static Optional<Header> platformHeader(String name) {
		try (InputStream in = Object.class.getModule().getResourceAsStream(name + ".class")) {
			if (in == null) return Optional.empty();
			ClassReader reader = new ClassReader(in);
			return Optional.of(new Header(reader.getSuperName(), List.of(reader.getInterfaces())));
		} catch (IOException | IllegalArgumentException ignored) {
			return Optional.empty();
		}
	}

	/** Search the class chain before considering maximally specific interface defaults. */
	@Nullable
	public ResolvedMethod resolveMethod(@Nonnull String owner, @Nonnull String name, @Nonnull String desc) {
		ClassNode cn = resolver.resolve(owner);
		if (cn == null) return null;
		ArrayDeque<String> interfaces = new ArrayDeque<>();
		Set<String> seen = new HashSet<>();
		while (cn != null && seen.add(cn.name)) {
			if (seen.size() > MAX_ANCESTORS) return null;
			MethodNode method = findMethod(cn, name, desc);
			if (method != null) return new ResolvedMethod(cn, method);
			if (name.startsWith("<")) return null;
			interfaces.addAll(cn.interfaces);
			if (cn.superName == null || "java/lang/Object".equals(cn.superName)) break;
			cn = resolver.resolve(cn.superName);
			if (cn == null) return null;
		}
		List<ResolvedMethod> candidates = new ArrayList<>();
		while (!interfaces.isEmpty()) {
			String itf = interfaces.remove();
			if (!seen.add(itf)) continue;
			if (seen.size() > MAX_ANCESTORS) return null;
			cn = resolver.resolve(itf);
			if (cn == null) return null;
			MethodNode method = findMethod(cn, name, desc);
			if (method != null && (method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_PRIVATE)) == 0) {
				candidates.add(new ResolvedMethod(cn, method));
			} else {
				interfaces.addAll(cn.interfaces);
			}
		}
		if (candidates.size() == 1) return candidates.getFirst();
		ResolvedMethod selected = null;
		for (ResolvedMethod candidate : candidates) {
			boolean shadowed = false;
			for (ResolvedMethod other : candidates) {
				if (other != candidate && Boolean.TRUE.equals(isAssignable(other.owner.name, candidate.owner.name))) {
					shadowed = true;
					break;
				}
			}
			if (!shadowed && (candidate.method.access & Opcodes.ACC_ABSTRACT) == 0) {
				if (selected != null) return null;
				selected = candidate;
			}
		}
		return selected;
	}

	/** Field resolution visits direct superinterfaces before the superclass. */
	@Nullable
	public ResolvedField resolveField(@Nonnull String owner, @Nonnull String name, @Nonnull String desc) {
		ClassNode cn = resolver.resolve(owner);
		if (cn == null) return null;
		ArrayDeque<String> work = new ArrayDeque<>();
		Set<String> seen = new HashSet<>();
		work.push(owner);
		while (!work.isEmpty()) {
			String type = work.pop();
			if (!seen.add(type)) continue;
			if (seen.size() > MAX_ANCESTORS) return null;
			cn = type.equals(owner) ? cn : resolver.resolve(type);
			if (cn == null) continue;
			for (FieldNode field : cn.fields) {
				if (field.name.equals(name) && field.desc.equals(desc)) return new ResolvedField(cn, field);
			}
			if (cn.superName != null) work.push(cn.superName);
			for (int i = cn.interfaces.size() - 1; i >= 0; i--) work.push(cn.interfaces.get(i));
		}
		return null;
	}

	@Nullable
	public static MethodNode findMethod(@Nonnull ClassNode owner, @Nonnull String name, @Nonnull String desc) {
		for (MethodNode method : owner.methods) {
			if (method.name.equals(name) && method.desc.equals(desc)) return method;
		}
		return null;
	}

	public record ResolvedMethod(@Nonnull ClassNode owner, @Nonnull MethodNode method) {}
	public record ResolvedField(@Nonnull ClassNode owner, @Nonnull FieldNode field) {}
	private record Header(String parent, List<String> interfaces) {}
}
