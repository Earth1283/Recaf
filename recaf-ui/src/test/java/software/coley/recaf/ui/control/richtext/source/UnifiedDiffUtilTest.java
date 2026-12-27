package software.coley.recaf.ui.control.richtext.source;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link UnifiedDiffUtil} and {@link PlugConstantsPopup#computePreview(String, List)}.
 */
class UnifiedDiffUtilTest {
	@Test
	void highlightsOnlyChangedSubstringWithoutShiftingLines() {
		String oldSrc = """
				public class Demo {
				    int a = 1;
				    int header = MAGIC ^ 0x1337;
				    int b = 2;
				    int c = 3;
				}""";
		String newSrc = """
				public class Demo {
				    int a = 1;
				    int header = 0xCAFEA989;
				    int b = 2;
				    int c = 3;
				}""";

		UnifiedDiffUtil.DiffResult res = UnifiedDiffUtil.diff(oldSrc, newSrc);
		assertEquals(1, res.added());
		assertEquals(1, res.deleted());
		assertEquals(5, res.rows().stream().filter(r -> r.kind() == UnifiedDiffUtil.Kind.SAME).count());

		UnifiedDiffUtil.Row del = res.rows().stream().filter(r -> r.kind() == UnifiedDiffUtil.Kind.DELETE).findFirst().orElseThrow();
		UnifiedDiffUtil.Row add = res.rows().stream().filter(r -> r.kind() == UnifiedDiffUtil.Kind.ADD).findFirst().orElseThrow();
		assertNotNull(del.inline());
		assertNotNull(add.inline());
		assertEquals("MAGIC ^ 0x1337", del.inline().changed());
		assertEquals("0xCAFEA989", add.inline().changed());
	}

	@Test
	void insertedLinesDoNotMarkSubsequentLinesAsChanged() {
		String oldSrc = "line1\nline2\nline3";
		String newSrc = "line1\nadded\nline2\nline3";
		UnifiedDiffUtil.DiffResult res = UnifiedDiffUtil.diff(oldSrc, newSrc);
		assertEquals(1, res.added());
		assertEquals(0, res.deleted());
		assertEquals(3, res.rows().stream().filter(r -> r.kind() == UnifiedDiffUtil.Kind.SAME).count());
	}

	@Test
	void plugConstantsEvaluatesKnownAndReportsMissingOperands() {
		var b1 = new PlugConstantsPopup.Binding("MAGIC", "0xCAFEBABE", true, true);
		var b2 = new PlugConstantsPopup.Binding("key", "0x1337", false, false);

		var partial = PlugConstantsPopup.computePreview("MAGIC ^ key", List.of(b1, b2));
		assertEquals("0xCAFEBABE ^ key", partial.substituted());
		assertNull(partial.result());
		assertEquals(List.of("key"), partial.missing());

		b2.enabled = true;
		var full = PlugConstantsPopup.computePreview("MAGIC ^ key", List.of(b1, b2));
		assertEquals("0xCAFEBABE ^ 0x1337", full.substituted());
		assertEquals("0xCAFEA989", full.result());
		assertTrue(full.missing().isEmpty());
	}
}
