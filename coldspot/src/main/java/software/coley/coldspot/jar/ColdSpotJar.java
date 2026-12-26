package software.coley.coldspot.jar;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import software.coley.coldspot.analysis.MethodSimplifier;
import software.coley.coldspot.program.WholeProgramSimplifier;
import software.coley.coldspot.vm.ClassResolver;
import software.coley.coldspot.vm.ColdConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * An archive, indexed by class file names from ASM (not by ZIP paths). Embedded JARs have independent
 * namespaces. Nothing is extracted or placed on the host class path.
 */
public final class ColdSpotJar implements ClassResolver {
	private static final int MAX_ENTRY_BYTES = 64 * 1024 * 1024;
	private static final int MAX_DEPTH = 8;
	private static final String VERSIONS = "META-INF/versions/";
	private final Map<String, Entry> entries = new LinkedHashMap<>();
	private final Map<String, ClassNode> base = new LinkedHashMap<>();
	private final Map<String, ColdSpotJar> nested = new LinkedHashMap<>();
	private final List<String> diagnostics = new ArrayList<>();
	private final String origin;
	private String comment;
	private boolean signed;
	private boolean ambiguous;

	private ColdSpotJar(String origin) {
		this.origin = origin;
	}

	/** Read the entire input, including resources, versioned classes and nested JARs. */
	@Nonnull
	public static ColdSpotJar read(@Nonnull Path path) throws IOException {
		ColdSpotJar jar = new ColdSpotJar(path.getFileName().toString());
		ReadBudget budget = new ReadBudget();
		// Check the central directory, including for inputs with a launch-script prefix.
		try (ZipFile zip = new ZipFile(path.toFile())) {
			jar.comment = zip.getComment();
			var entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				try (InputStream stream = zip.getInputStream(entry)) {
					jar.add(entry, stream, budget, 0);
				}
			}
		}
		return jar;
	}

	private void add(ZipEntry entry, InputStream stream, ReadBudget budget, int depth) throws IOException {
		String name = entry.getName();
		if (entries.containsKey(name)) throw new IOException("Duplicate ZIP entry " + origin + "!" + name);
		if (--budget.entries < 0) throw new IOException("JAR entry limit exceeded in " + origin);
		int limit = Math.min(MAX_ENTRY_BYTES, budget.bytes);
		if (entry.getSize() > limit) throw new IOException("Entry size limit exceeded at " + origin + "!" + name);
		byte[] bytes = stream.readNBytes(limit + 1);
		if (bytes.length > limit) throw new IOException("Entry size limit exceeded at " + origin + "!" + name);
		budget.bytes -= bytes.length;
		if (entry.getSize() >= 0 && entry.getSize() != bytes.length || entry.getCrc() >= 0 && crc(bytes) != entry.getCrc())
			throw new IOException("Corrupt ZIP entry " + origin + "!" + name);
		ClassNode node = null;
		String upper = name.toUpperCase(Locale.ROOT);
		if (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA")
				|| upper.endsWith(".DSA") || upper.endsWith(".EC"))) signed = true;
		if (name.endsWith(".class") && !entry.isDirectory()) {
			try {
				if (bytes.length < 10 || bytes[0] != (byte) 0xCA || bytes[1] != (byte) 0xFE ||
						bytes[2] != (byte) 0xBA || bytes[3] != (byte) 0xBE) throw new IllegalArgumentException("Not a class file");
				ClassNode parsed = new ClassNode();
				new ClassReader(bytes).accept(parsed, ClassReader.EXPAND_FRAMES);
				node = parsed;
				if (name.startsWith(VERSIONS)) {
					if (!node.name.equals("module-info")) ambiguous = true;
				} else if (base.putIfAbsent(node.name, node) != null) {
					ambiguous = true;
					diagnostics.add(origin + "!" + name + " shadows another class named " + node.name);
				}
			} catch (RuntimeException invalid) {
				ambiguous = true;
				diagnostics.add(origin + "!" + name + " retained unchanged: " + invalid);
			}
		} else if (upper.endsWith(".JAR") && bytes.length >= 4 && bytes[0] == 'P' && bytes[1] == 'K') {
			if (depth >= MAX_DEPTH) throw new IOException("Nested JAR depth limit exceeded at " + origin);
			ColdSpotJar child = new ColdSpotJar(origin + "!" + name);
			try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
				ZipEntry member;
				while ((member = zip.getNextEntry()) != null) child.add(member, zip, budget, depth + 1);
			}
			nested.put(name, child);
		}
		entries.put(name, new Entry(entry, bytes, node));
	}

	private static long crc(byte[] bytes) {
		CRC32 crc = new CRC32();
		crc.update(bytes);
		return crc.getValue();
	}

	/** All parsed classes keyed by their exact archive paths, including multi-release alternatives. */
	@Nonnull
	public Map<String, ClassNode> classEntries() {
		Map<String, ClassNode> nodes = new LinkedHashMap<>();
		entries.forEach((path, entry) -> {
			if (entry.node != null) nodes.put(path, entry.node);
		});
		return Collections.unmodifiableMap(nodes);
	}

	/** Base definitions visible to the class resolver. Multi-release alternatives never replace these. */
	@Nonnull
	public Collection<ClassNode> classes() {
		return Collections.unmodifiableCollection(base.values());
	}

	@Nonnull
	public Map<String, ColdSpotJar> nestedJars() {
		return Collections.unmodifiableMap(nested);
	}

	@Nonnull
	public List<String> diagnostics() {
		return List.copyOf(diagnostics);
	}

	@Override
	@Nullable
	public ClassNode resolve(@Nonnull String internalName) {
		return base.get(internalName);
	}

	/** Process a fresh archive and atomically publish a separate output file after verification. */
	@Nonnull
	public static Report simplify(@Nonnull Path input, @Nonnull Path output, @Nonnull ColdConfig config,
	                              boolean removeDeadMembers) throws IOException {
		if (Files.exists(output) && Files.isSameFile(input, output))
			throw new IOException("Choose a separate output JAR");
		ColdSpotJar jar = read(input);
		Report report = new Report();
		boolean modified = jar.optimize(config, removeDeadMembers, report);
		Path parent = output.toAbsolutePath().getParent();
		Files.createDirectories(parent);
		Path temp = Files.createTempFile(parent, ".coldspot-", ".jar");
		try {
			try (OutputStream out = Files.newOutputStream(temp)) {
				if (modified) jar.write(out);
				else Files.copy(input, out);
			}
			try {
				Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException ignored) {
				Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(temp);
		}
		return report;
	}

	private boolean optimize(ColdConfig config, boolean removeMembers, Report report) throws IOException {
		report.archives++;
		report.diagnostics.addAll(diagnostics);
		Set<ClassNode> changed = new HashSet<>();
		for (Entry entry : entries.values()) {
			if (entry.node != null) {
				report.classes++;
				report.methods += entry.node.methods.size();
				report.before += instructionCount(entry.node);
			}
		}
		if (signed) throw new IOException("Refusing to invalidate JAR signatures in " + origin);
		if (!ambiguous) {
			var stats = new WholeProgramSimplifier().simplify(base.values(), this, config, null, removeMembers,
					WholeProgramSimplifier.DEFAULT_MAX_ITERATIONS, changed::add);
			report.callsFolded += stats.callsFolded();
			report.fieldsFolded += stats.staticFieldsFolded();
			report.computationsFolded += stats.computationsFolded();
			report.methodsRemoved += stats.deadMethodsRemoved();
			report.fieldsRemoved += stats.deadFieldsRemoved();
			report.fallback += stats.methodsUsingFallback();
		} else {
			// A versioned definition may have different effects, fields and callees. Use only facts
			// local to the method and safe JDK intrinsics when there is no single program-wide view.
			MethodSimplifier local = new MethodSimplifier(ignored -> null, config, null);
			for (Entry entry : entries.values()) {
				if (entry.node == null) continue;
				for (MethodNode method : entry.node.methods) {
					var changes = local.simplify(entry.node, method, true, true, WholeProgramSimplifier.DEFAULT_MAX_ITERATIONS, ignored -> {});
					if (changes.changed()) changed.add(entry.node);
					report.callsFolded += changes.calls();
					report.computationsFolded += changes.computations();
					if (changes.usedFallback()) report.fallback++;
				}
			}
		}

		boolean modified = false;
		for (Entry entry : entries.values()) {
			String name = entry.meta.getName();
			if (entry.node != null) {
				if (changed.contains(entry.node)) {
					try {
						entry.bytes = ClassEmitter.write(entry.node, entry.bytes);
						report.changed++;
						modified = true;
					} catch (RuntimeException | org.objectweb.asm.tree.analysis.AnalyzerException failure) {
						if (removeMembers) throw new IOException("Cannot verify " + origin + "!" + name, failure);
						report.diagnostics.add(origin + "!" + name + " retained unchanged: " + failure);
						entry.node = new ClassNode();
						new ClassReader(entry.bytes).accept(entry.node, ClassReader.EXPAND_FRAMES);
					}
				}
				report.after += instructionCount(entry.node);
			}
			ColdSpotJar child = nested.get(name);
			if (child != null && child.optimize(config, removeMembers, report)) {
				ByteArrayOutputStream bytes = new ByteArrayOutputStream();
				child.write(bytes);
				entry.bytes = bytes.toByteArray();
				modified = true;
			}
		}
		return modified;
	}

	private static long instructionCount(ClassNode node) {
		long count = 0;
		for (MethodNode method : node.methods)
			for (var instruction : method.instructions)
				if (instruction.getOpcode() >= 0) count++;
		return count;
	}

	private void write(OutputStream stream) throws IOException {
		try (ZipOutputStream output = new ZipOutputStream(stream)) {
			if (comment != null) output.setComment(comment);
			for (Entry entry : entries.values()) {
				ZipEntry meta = new ZipEntry(entry.meta.getName());
				if (entry.meta.getTime() >= 0) meta.setTime(entry.meta.getTime());
				meta.setComment(entry.meta.getComment());
				meta.setExtra(entry.meta.getExtra());
				// Some launchers map embedded dependency JARs directly from the parent archive.
				if (entry.meta.getMethod() == ZipEntry.STORED) {
					meta.setMethod(ZipEntry.STORED);
					meta.setSize(entry.bytes.length);
					meta.setCrc(crc(entry.bytes));
				}
				output.putNextEntry(meta);
				output.write(entry.bytes);
				output.closeEntry();
			}
		}
	}

	private static final class ReadBudget {
		int entries = 100_000;
		int bytes = 256 * 1024 * 1024;
	}

	private static final class Entry {
		final ZipEntry meta;
		byte[] bytes;
		ClassNode node;

		Entry(ZipEntry meta, byte[] bytes, ClassNode node) {
			this.meta = meta;
			this.bytes = bytes;
			this.node = node;
		}
	}

	/** Per-input totals, including nested JARs. */
	public static final class Report {
		private int archives, classes, methods, changed, callsFolded, fieldsFolded, computationsFolded, fallback;
		private int methodsRemoved, fieldsRemoved;
		private long before, after;
		private final List<String> diagnostics = new ArrayList<>();

		public int archives() { return archives; }
		public int classes() { return classes; }
		public int methods() { return methods; }
		public int changedClasses() { return changed; }
		public int callsFolded() { return callsFolded; }
		public int fieldsFolded() { return fieldsFolded; }
		public int computationsFolded() { return computationsFolded; }
		public int methodsUsingFallback() { return fallback; }
		public int methodsRemoved() { return methodsRemoved; }
		public int fieldsRemoved() { return fieldsRemoved; }
		public long instructionsBefore() { return before; }
		public long instructionsAfter() { return after; }
		public List<String> diagnostics() { return List.copyOf(diagnostics); }
	}
}
