package software.coley.recaf.ui.control.richtext.codelens;

import jakarta.annotation.Nonnull;
import org.fxmisc.richtext.CodeArea;
import software.coley.collections.Unchecked;
import software.coley.recaf.ui.control.richtext.AbstractLineItemTracking;
import software.coley.recaf.ui.control.richtext.Editor;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Tracking for {@link CodeLensItem} headers displayed above declaration lines in an {@link Editor}.
 */
public class CodeLensTracking extends AbstractLineItemTracking<CodeLensItem, CodeLensInvalidationListener> {
	/** Key for {@link Editor#getComponent(String)}. */
	public static final String COMPONENT_KEY = "codelens-tracking";
	private static final List<String> CODELENS_PARAGRAPH_STYLE = List.of("codelens-line");
	private final Set<Integer> styledParagraphs = new HashSet<>();

	/**
	 * Synchronizes paragraph CSS classes on the editor's {@link CodeArea} so lines with CodeLens headers
	 * reserve vertical space above their text. Must be called on the JavaFX application thread.
	 */
	public void syncParagraphStyles() {
		Editor localEditor = editor;
		if (localEditor == null)
			return;
		CodeArea area = localEditor.getCodeArea();
		int paragraphCount = area.getParagraphs().size();

		Set<Integer> targetParagraphs = new HashSet<>();
		synchronized (items) {
			for (Integer line : items.keySet()) {
				int p = line - 1;
				if (p >= 0 && p < paragraphCount)
					targetParagraphs.add(p);
			}
		}

		for (Integer oldP : styledParagraphs) {
			if (!targetParagraphs.contains(oldP) && oldP >= 0 && oldP < paragraphCount)
				area.setParagraphStyle(oldP, Collections.emptyList());
		}
		for (Integer newP : targetParagraphs) {
			if (!styledParagraphs.contains(newP))
				area.setParagraphStyle(newP, CODELENS_PARAGRAPH_STYLE);
		}
		styledParagraphs.clear();
		styledParagraphs.addAll(targetParagraphs);
	}

	@Override
	public void uninstall(@Nonnull Editor editor) {
		CodeArea area = editor.getCodeArea();
		int paragraphCount = area.getParagraphs().size();
		for (Integer p : styledParagraphs) {
			if (p >= 0 && p < paragraphCount)
				area.setParagraphStyle(p, Collections.emptyList());
		}
		styledParagraphs.clear();
		super.uninstall(editor);
	}

	@Override
	protected void notifyListeners(@Nonnull String failureMessage) {
		Unchecked.checkedForEach(listeners, CodeLensInvalidationListener::onCodeLensInvalidation,
				(listener, t) -> logger.error(failureMessage, t));
	}

	@Override
	protected int getLine(@Nonnull CodeLensItem item) {
		return item.line();
	}

	@Override
	protected CodeLensItem withLine(@Nonnull CodeLensItem item, int newLine) {
		return item.withLine(newLine);
	}
}
