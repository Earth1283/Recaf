package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import software.coley.coldspot.jar.ColdSpotJar;
import software.coley.coldspot.vm.ColdConfig;
import software.coley.coldspot.vm.MapClassResolver;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ColdSpotJarTest {
	@TempDir
	Path temp;

	// Only this test fixture is defined on the host JVM. The real-JAR tests never load their input classes.
	public static class Fixture {
		private static int counter;
		private static int unused = bump();

		private static int bump() {
			return ++counter;
		}

		public static int count() {
			return counter;
		}

		public static int run(int input) {
			int discarded = bump();
			long ignored = 1234567890123L;
			if (((input * 2) & 1) != 0) return -100;
			return switch (input & 1) {
				case 0 -> 42;
				case 1 -> 7;
				case 2 -> -200;
				default -> -300;
			};
		}

		private static int residue(int n) {
			return (n * 4) & 3;
		}

		public static int loop(int n) {
			int sum = 0;
			for (int i = 0; i < n; i++) {
				if (residue(i) != 0) return -400;
				sum += i;
			}
			return sum;
		}

		public static int handler(int n) {
			int local = 41;
			try {
				int discarded = 42 / n;
				local = 2;
			} catch (ArithmeticException ex) {
				return local + 1;
			}
			return local;
		}

		private static int orphan() {
			return unused;
		}
	}

	private static final String ENTRY = Fixture.class.getName().replace('.', '/') + ".class";

	@Test
	void writesVerifiableClassesPreservingEffectsAndResources() throws Exception {
		Path source = temp.resolve("in.jar");
		Path target = temp.resolve("out.jar");
		byte[] resource = {1, 2, 0, -1};
		byte[] nested = archive(Map.of(ENTRY, fixture(), "example.bin", resource));
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes());
		entries.put(ENTRY, fixture());
		entries.put("plugin.yml", resource);
		entries.put("lib/child.jar", nested);
		byte[] original = archive(entries);
		Files.write(source, original);

		MapClassResolver resolver = new MapClassResolver().addJar(source);
		assertEquals(1, resolver.classes().size());
		assertNotNull(resolver.resolve(ENTRY.substring(0, ENTRY.length() - 6)));
		var report = ColdSpotJar.simplify(source, target, new ColdConfig(2000, 12, 4, true), true);
		assertArrayEquals(original, Files.readAllBytes(source));
		assertEquals(2, report.archives());
		assertEquals(2, report.changedClasses());
		assertEquals(4, report.methodsRemoved(), "orphan and the now-unreferenced residue helper in each archive");
		assertEquals(2, report.fieldsRemoved());
		assertTrue(report.instructionsAfter() < report.instructionsBefore());
		assertTrue(report.methodsUsingFallback() >= 2);
		assertEquals(1, ColdSpotJar.read(target).nestedJars().get("lib/child.jar").classes().size());

		try (ZipFile output = new ZipFile(target.toFile())) {
			assertEquals(entries.size(), output.size());
			assertEquals("sample archive", output.getComment());
			assertEquals(ZipEntry.STORED, output.getEntry("lib/child.jar").getMethod());
			assertEquals("uncompressed dependency", output.getEntry("lib/child.jar").getComment());
			assertArrayEquals(resource, output.getInputStream(output.getEntry("plugin.yml")).readAllBytes());
			byte[] transformed = output.getInputStream(output.getEntry(ENTRY)).readAllBytes();
			ClassNode parsed = new ClassNode();
			new ClassReader(transformed).accept(parsed, 0);
			var run = parsed.methods.stream().filter(m -> m.name.equals("run")).findFirst().orElseThrow();
			for (var op : run.instructions) {
				if (op instanceof LookupSwitchInsnNode lookup) assertTrue(lookup.keys.size() <= 2);
				if (op instanceof TableSwitchInsnNode table) assertTrue(table.labels.size() <= 2);
				if (op instanceof org.objectweb.asm.tree.IntInsnNode push)
					assertTrue(push.operand > -100, "dead arm left in run");
			}
			var loop = parsed.methods.stream().filter(m -> m.name.equals("loop")).findFirst().orElseThrow();
			for (var op : loop.instructions) {
				if (op instanceof org.objectweb.asm.tree.IntInsnNode push) assertNotEquals(-400, push.operand);
				assertFalse(op instanceof org.objectweb.asm.tree.MethodInsnNode, "pure helper call remains");
			}

			Class<?> type = new ClassLoader(null) {
				Class<?> define() { return defineClass(null, transformed, 0, transformed.length); }
			}.define();
			assertEquals(1, type.getMethod("count").invoke(null), "initializer effects must survive removal of unused");
			for (int n = -5; n < 100; n++) {
				assertEquals(Fixture.run(n), type.getMethod("run", int.class).invoke(null, n));
				assertEquals(Fixture.loop(n), type.getMethod("loop", int.class).invoke(null, n));
				assertEquals(Fixture.handler(n), type.getMethod("handler", int.class).invoke(null, n));
			}
			assertEquals(106, type.getMethod("count").invoke(null));
		}
	}

	@Test
	void preservesUnreadableEntriesAndKeepsMultiReleaseClassesSeparate() throws Exception {
		Path source = temp.resolve("multi.jar");
		Path output = temp.resolve("out.jar");
		byte[] malformed = {1, 2, 3};
		String version = "META-INF/versions/17/" + ENTRY;
		Files.write(source, archive(Map.of(ENTRY, fixture(), version, fixture(), "invalid.class", malformed)));
		ColdSpotJar jar = ColdSpotJar.read(source);
		assertEquals(1, jar.classes().size());
		assertEquals(2, jar.classEntries().size());
		assertNotSame(jar.classEntries().get(ENTRY), jar.classEntries().get(version));
		assertEquals(1, jar.diagnostics().size());
		ColdSpotJar.Report report = ColdSpotJar.simplify(source, output, ColdConfig.DEFAULT, true);
		assertEquals(2, report.classes());
		assertEquals(0, report.methodsRemoved());
		assertEquals(1, report.diagnostics().size());
		try (ZipFile zip = new ZipFile(output.toFile())) {
			assertArrayEquals(malformed, zip.getInputStream(zip.getEntry("invalid.class")).readAllBytes());
			assertNotNull(zip.getEntry(version));
		}
	}

	@Test
	void rejectsInputOverwriteAndDoesNotPublishBrokenSignatures() throws Exception {
		Path source = temp.resolve("signed.jar");
		Path output = temp.resolve("out.jar");
		byte[] bytes = archive(Map.of(ENTRY, fixture(), "META-INF/TEST.SF", new byte[]{42}));
		Files.write(source, bytes);
		assertThrows(IOException.class, () -> ColdSpotJar.simplify(source, source, ColdConfig.DEFAULT, false));
		assertThrows(IOException.class, () -> ColdSpotJar.simplify(source, output, ColdConfig.DEFAULT, false));
		assertArrayEquals(bytes, Files.readAllBytes(source));
		assertFalse(Files.exists(output));
	}

	@Test
	void rejectsCorruptArchivesWithoutReplacingPreviousResults() throws Exception {
		Path source = temp.resolve("bad.jar");
		Path output = temp.resolve("out.jar");
		Files.writeString(output, "existing output");
		Files.writeString(source, "not a ZIP");
		assertThrows(IOException.class, () -> ColdSpotJar.simplify(source, output, ColdConfig.DEFAULT, false));
		byte[] bytes = archive(Map.of(ENTRY, fixture()));
		Files.write(source, java.util.Arrays.copyOf(bytes, bytes.length - 40));
		assertThrows(IOException.class, () -> ColdSpotJar.read(source));
		assertEquals("existing output", Files.readString(output));
	}

	private static byte[] fixture() throws IOException {
		try (InputStream stream = Fixture.class.getResourceAsStream("/" + ENTRY)) {
			assertNotNull(stream);
			return stream.readAllBytes();
		}
	}

	private static byte[] archive(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			zip.setComment("sample archive");
			for (var entry : entries.entrySet()) {
				ZipEntry metadata = new ZipEntry(entry.getKey());
				if (entry.getKey().endsWith(".jar")) {
					metadata.setMethod(ZipEntry.STORED);
					metadata.setSize(entry.getValue().length);
					metadata.setComment("uncompressed dependency");
					CRC32 crc = new CRC32();
					crc.update(entry.getValue());
					metadata.setCrc(crc.getValue());
				}
				zip.putNextEntry(metadata);
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
