package software.coley.coldspot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import software.coley.coldspot.jar.ColdSpotJar;
import software.coley.coldspot.vm.ColdConfig;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Run via :coldspot:realJars. No fixture class is defined or executed by the test JVM. */
@EnabledIfSystemProperty(named = "coldspot.realJars", matches = ".+")
class RealJarsTest {
	@Test
	void roundTripCorpus(@TempDir Path output) throws IOException {
		Path root = Path.of(System.getProperty("coldspot.realJars"));
		List<Path> jars;
		try (var files = Files.walk(root)) {
			jars = files.filter(Files::isRegularFile).filter(RealJarsTest::isJar).sorted().toList();
		}
		assertFalse(jars.isEmpty(), "Expected local JARs under " + root);
		long before = 0, after = 0;
		int classes = 0, methods = 0, archives = 0, changed = 0, fallback = 0, calls = 0;
		for (Path input : jars) {
			Path relative = root.relativize(input);
			Path target = output.resolve(relative);
			ColdSpotJar.Report report = ColdSpotJar.simplify(input, target, ColdConfig.DEFAULT, false);
			assertTrue(report.diagnostics().isEmpty(), () -> relative + " " + report.diagnostics());
			try (var source = Files.newInputStream(input); var result = Files.newInputStream(target)) {
				assertEquals(report.classes(), compare(relative.toString(), source, result), relative.toString());
			}
			System.out.printf("%s  classes=%d changed=%d methods=%d instructions=%d->%d calls=%d fallback=%d%n",
					relative, report.classes(), report.changedClasses(), report.methods(), report.instructionsBefore(),
					report.instructionsAfter(), report.callsFolded(), report.methodsUsingFallback());
			archives += report.archives();
			classes += report.classes();
			changed += report.changedClasses();
			methods += report.methods();
			calls += report.callsFolded();
			fallback += report.methodsUsingFallback();
			before += report.instructionsBefore();
			after += report.instructionsAfter();
		}
		System.out.printf("TOTAL files=%d archives=%d classes=%d changed=%d methods=%d instructions=%d->%d calls=%d fallback=%d%n",
				jars.size(), archives, classes, changed, methods, before, after, calls, fallback);
		assertTrue(after < before, "Expected net dead-code elimination on the corpus");
	}

	private static boolean isJar(Path path) {
		return path.toString().toLowerCase(Locale.ROOT).endsWith(".jar");
	}

	private static int compare(String name, InputStream original, InputStream rewritten) throws IOException {
		int classes = 0;
		try (var before = new ZipInputStream(original); var after = new ZipInputStream(rewritten)) {
			for (ZipEntry entry; (entry = before.getNextEntry()) != null; ) {
				String path = name + "!" + entry.getName();
				ZipEntry output = after.getNextEntry();
				assertNotNull(output, path);
				assertEquals(entry.getName(), output.getName(), path);
				byte[] source = before.readAllBytes();
				byte[] result = after.readAllBytes();
				if (entry.getName().endsWith(".class")) {
					ClassReader a = new ClassReader(source), b = new ClassReader(result);
					assertEquals(a.getClassName(), b.getClassName(), path);
					assertEquals(a.getSuperName(), b.getSuperName(), path);
					assertEquals(a.getAccess(), b.getAccess(), path);
					classes++;
				} else if (entry.getName().toLowerCase(Locale.ROOT).endsWith(".jar") &&
						source.length >= 4 && source[0] == 'P' && source[1] == 'K') {
					classes += compare(path, new ByteArrayInputStream(source), new ByteArrayInputStream(result));
				} else assertTrue(Arrays.equals(source, result), path);
			}
			assertNull(after.getNextEntry(), "Additional ZIP entry in " + name);
		}
		return classes;
	}
}
