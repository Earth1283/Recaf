package software.coley.coldspot.jar;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicVerifier;

/** Writes stack-neutral edits using original expanded frames. No application class loading for common-super queries. */
final class ClassEmitter {
	private ClassEmitter() {}

	static byte[] write(ClassNode node, byte[] original) throws AnalyzerException {
		ClassWriter writer = new ClassWriter(new ClassReader(original), 0);
		node.accept(writer);
		byte[] bytes = writer.toByteArray();
		ClassNode check = new ClassNode();
		new ClassReader(bytes).accept(check, ClassReader.EXPAND_FRAMES);
		Analyzer<?> verifier = new Analyzer<>(new BasicVerifier());
		for (MethodNode method : check.methods) {
			if ((method.access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) != 0) continue;
			verifier.analyze(check.name, method);
		}
		return bytes;
	}
}
