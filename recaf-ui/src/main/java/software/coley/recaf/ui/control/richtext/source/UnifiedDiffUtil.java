package software.coley.recaf.ui.control.richtext.source;

import jakarta.annotation.Nonnull;
import jakarta.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure, testable GitHub-style unified LCS line diff with exact intra-line prefix/suffix substring highlights.
 */
public final class UnifiedDiffUtil {
	private static final int MAX_LCS_CELLS = 1_500_000;

	private UnifiedDiffUtil() {}

	/**
	 * Compute a unified line diff between {@code oldText} and {@code newText}, pairing adjacent
	 * removed/added blocks to highlight only the exact modified substring within each line.
	 */
	@Nonnull
	public static DiffResult diff(@Nonnull String oldText, @Nonnull String newText) {
		String[] a = oldText.split("\n", -1);
		String[] b = newText.split("\n", -1);
		int m = a.length;
		int n = b.length;
		List<Row> rows = new ArrayList<>(Math.max(m, n) + 8);

		if ((long) (m + 1) * (n + 1) <= MAX_LCS_CELLS) {
			int[][] dp = new int[m + 1][n + 1];
			for (int i = m - 1; i >= 0; i--) {
				for (int j = n - 1; j >= 0; j--) {
					if (a[i].equals(b[j]))
						dp[i][j] = 1 + dp[i + 1][j + 1];
					else
						dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
				}
			}
			int i = 0;
			int j = 0;
			while (i < m && j < n) {
				if (a[i].equals(b[j])) {
					rows.add(new Row(Kind.SAME, i + 1, j + 1, b[j], null));
					i++;
					j++;
				} else if (dp[i + 1][j] >= dp[i][j + 1]) {
					rows.add(new Row(Kind.DELETE, i + 1, null, a[i], null));
					i++;
				} else {
					rows.add(new Row(Kind.ADD, null, j + 1, b[j], null));
					j++;
				}
			}
			while (i < m) rows.add(new Row(Kind.DELETE, i + 1, null, a[i++], null));
			while (j < n) rows.add(new Row(Kind.ADD, null, j + 1, b[j++], null));
		} else {
			// Fallback for huge files: trim shared prefix/suffix only.
			int pre = 0;
			int min = Math.min(m, n);
			while (pre < min && a[pre].equals(b[pre])) pre++;
			int ae = m;
			int be = n;
			while (ae > pre && be > pre && a[ae - 1].equals(b[be - 1])) {
				ae--;
				be--;
			}
			for (int i = 0; i < pre; i++) rows.add(new Row(Kind.SAME, i + 1, i + 1, a[i], null));
			for (int i = pre; i < ae; i++) rows.add(new Row(Kind.DELETE, i + 1, null, a[i], null));
			for (int j = pre; j < be; j++) rows.add(new Row(Kind.ADD, null, j + 1, b[j], null));
			for (int i = ae, j = be; i < m; i++, j++) rows.add(new Row(Kind.SAME, i + 1, j + 1, a[i], null));
		}

		// Pair adjacent DELETE/ADD rows 1:1 to compute exact intra-line highlights.
		int added = 0;
		int deleted = 0;
		int k = 0;
		while (k < rows.size()) {
			if (rows.get(k).kind() == Kind.DELETE) {
				int delStart = k;
				while (k < rows.size() && rows.get(k).kind() == Kind.DELETE) {
					deleted++;
					k++;
				}
				int addStart = k;
				while (k < rows.size() && rows.get(k).kind() == Kind.ADD) {
					added++;
					k++;
				}
				int pairs = Math.min(addStart - delStart, k - addStart);
				for (int p = 0; p < pairs; p++) {
					Row delRow = rows.get(delStart + p);
					Row addRow = rows.get(addStart + p);
					InlineParts parts = splitInline(delRow.text(), addRow.text());
					if (parts.prefix().length() + parts.suffix().length() >= 2) {
						rows.set(delStart + p, new Row(Kind.DELETE, delRow.oldLine(), null, delRow.text(),
								new InlineHighlight(parts.prefix(), parts.oldMid(), parts.suffix())));
						rows.set(addStart + p, new Row(Kind.ADD, null, addRow.newLine(), addRow.text(),
								new InlineHighlight(parts.prefix(), parts.newMid(), parts.suffix())));
					}
				}
			} else {
				if (rows.get(k).kind() == Kind.ADD)
					added++;
				k++;
			}
		}

		return new DiffResult(rows, added, deleted);
	}

	/** Splits two lines into shared prefix, exact changed middle segments, and shared suffix. */
	@Nonnull
	public static InlineParts splitInline(@Nonnull String oldLine, @Nonnull String newLine) {
		int pre = 0;
		int minLen = Math.min(oldLine.length(), newLine.length());
		while (pre < minLen && oldLine.charAt(pre) == newLine.charAt(pre))
			pre++;
		int oldEnd = oldLine.length();
		int newEnd = newLine.length();
		while (oldEnd > pre && newEnd > pre && oldLine.charAt(oldEnd - 1) == newLine.charAt(newEnd - 1)) {
			oldEnd--;
			newEnd--;
		}
		return new InlineParts(
				oldLine.substring(0, pre),
				oldLine.substring(pre, oldEnd),
				newLine.substring(pre, newEnd),
				oldLine.substring(oldEnd)
		);
	}

	public enum Kind {
		SAME, ADD, DELETE
	}

	public record InlineHighlight(@Nonnull String prefix, @Nonnull String changed, @Nonnull String suffix) {}

	public record InlineParts(@Nonnull String prefix, @Nonnull String oldMid, @Nonnull String newMid, @Nonnull String suffix) {}

	public record Row(@Nonnull Kind kind, @Nullable Integer oldLine, @Nullable Integer newLine,
	                  @Nonnull String text, @Nullable InlineHighlight inline) {}

	public record DiffResult(@Nonnull List<Row> rows, int added, int deleted) {
		public boolean hasChanges() {
			return added > 0 || deleted > 0;
		}
	}
}
