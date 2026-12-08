package software.coley.recaf.ui.control.richtext.inlay;

import jakarta.annotation.Nonnull;
import software.coley.collections.Unchecked;
import software.coley.recaf.ui.control.richtext.AbstractLineItemTracking;
import software.coley.recaf.ui.control.richtext.Editor;

/**
 * Tracking for {@link InlayHint} items displayed in an {@link Editor}.
 */
public class InlayHintTracking extends AbstractLineItemTracking<InlayHint, InlayHintInvalidationListener> {
	/** Key for {@link Editor#getComponent(String)}. */
	public static final String COMPONENT_KEY = "inlay-hint-tracking";

	@Override
	protected void notifyListeners(@Nonnull String failureMessage) {
		Unchecked.checkedForEach(listeners, InlayHintInvalidationListener::onInlayHintInvalidation,
				(listener, t) -> logger.error(failureMessage, t));
	}

	@Override
	protected int getLine(@Nonnull InlayHint item) {
		return item.line();
	}

	@Override
	protected InlayHint withLine(@Nonnull InlayHint item, int newLine) {
		return item.withLine(newLine);
	}
}
