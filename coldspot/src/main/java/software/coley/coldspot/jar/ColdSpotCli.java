package software.coley.coldspot.jar;

import software.coley.coldspot.vm.ColdConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** Batch driver for the standalone simplifier. Only ColdSpot and its dependencies belong on the class path. */
public final class ColdSpotCli {
	private ColdSpotCli() {}

	public static void main(String[] args) throws IOException {
		if (args.length < 2 || args.length > 3 || (args.length == 3 && !"--remove-dead-members".equals(args[2])))
			throw new IllegalArgumentException("Usage: ColdSpotCli <input.jar|directory> <output.jar|directory> [--remove-dead-members]");
		Path input = Path.of(args[0]).toAbsolutePath().normalize();
		Path output = Path.of(args[1]).toAbsolutePath().normalize();
		boolean directory = Files.isDirectory(input);
		if (directory && output.startsWith(input)) throw new IOException("Choose an output outside the input tree");
		List<Path> paths;
		if (directory) {
			try (var files = Files.walk(input)) {
				paths = files.filter(Files::isRegularFile)
						.filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
						.sorted().toList();
			}
		} else paths = List.of(input);
		if (paths.isEmpty()) throw new IOException("No JARs found under " + input);
		long before = 0, after = 0;
		int archives = 0, classes = 0, methods = 0, changed = 0, calls = 0, fields = 0, computations = 0, fallback = 0;
		int warnings = 0;
		for (Path path : paths) {
			Path target = directory ? output.resolve(input.relativize(path)) : output;
			long start = System.nanoTime();
			var result = ColdSpotJar.simplify(path, target, ColdConfig.DEFAULT, args.length == 3);
			result.diagnostics().forEach(System.err::println);
			System.out.printf(Locale.ROOT, "%s  classes=%d changed=%d methods=%d insns=%d->%d calls=%d fields=%d arithmetic=%d fallback=%d removedMethods=%d removedFields=%d warnings=%d time=%.2fs%n",
					directory ? input.relativize(path) : path.getFileName(), result.classes(), result.changedClasses(),
					result.methods(), result.instructionsBefore(), result.instructionsAfter(), result.callsFolded(),
					result.fieldsFolded(), result.computationsFolded(), result.methodsUsingFallback(), result.methodsRemoved(),
					result.fieldsRemoved(), result.diagnostics().size(), (System.nanoTime() - start) / 1e9);
			archives += result.archives();
			classes += result.classes();
			methods += result.methods();
			changed += result.changedClasses();
			before += result.instructionsBefore();
			after += result.instructionsAfter();
			calls += result.callsFolded();
			fields += result.fieldsFolded();
			computations += result.computationsFolded();
			fallback += result.methodsUsingFallback();
			warnings += result.diagnostics().size();
		}
		System.out.printf("TOTAL files=%d archives=%d classes=%d changed=%d methods=%d insns=%d->%d calls=%d fields=%d arithmetic=%d fallback=%d warnings=%d%n",
				paths.size(), archives, classes, changed, methods, before, after, calls, fields, computations, fallback, warnings);
	}
}
