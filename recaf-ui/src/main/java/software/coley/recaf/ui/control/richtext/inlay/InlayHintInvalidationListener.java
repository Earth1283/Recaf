package software.coley.recaf.ui.control.richtext.inlay;

import software.coley.recaf.behavior.PrioritySortable;

/**
 * Listener notified when {@link InlayHintTracking} items change.
 */
public interface InlayHintInvalidationListener extends PrioritySortable {
	/**
	 * Called when inlay hints are added, removed, or cleared.
	 */
	void onInlayHintInvalidation();

	@Override
	default int getPriority() {
		return 0;
	}
}
