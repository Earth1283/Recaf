package software.coley.recaf.services.decompile;

import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class ByteArrayLayoutTest {
	@Test
	void longInlineAndVerticalInitializersGetTheSameRows() {
		var values = Collections.nCopies(30, "-128, 0, 127");
		String inline = "    use(new byte[]{" + String.join(", ", values) + "}, 42);";
		String vertical = inline.replace(", ", ",\n        ").replace("},\n        42", "}, 42");
		String result = ByteArrayLayout.format(inline);
		assertEquals(result, ByteArrayLayout.format(vertical));
		assertEquals(inline.replaceAll("\\s", ""), result.replaceAll("\\s", ""));
		assertTrue(result.lines().allMatch(line -> line.length() <= 120));
		assertTrue(result.lines().count() < 10);
		assertEquals(result, ByteArrayLayout.format(result));
		assertEquals(result.replace("\n", "\r\n"), ByteArrayLayout.format(vertical.replace("\n", "\r\n")));
	}

	@Test
	void leavesLiteralsCommentsExpressionsAndShortArraysAlone() {
		String array = "new byte[]{" + "10, ".repeat(50) + "11}";
		for (String source : new String[]{"// " + array, "/* " + array + " */", "String s = \"" + array + "\";",
				"\"\"\"\n" + array + "\n\"\"\"", array.replace("11}", "f()}"), "new byte[]{1, 2}"})
			assertSame(source, ByteArrayLayout.format(source));
	}
}
