package software.coley.recaf.ui.control.richtext.codelens;

import software.coley.recaf.behavior.PrioritySortable;

/**
 * Listener notified when {@link CodeLensTracking} items change.
 */
public interface CodeLensInvalidationListener extends PrioritySortable {
	/**
	 * Called when CodeLens items are added, removed, or cleared.
	 */
	void onCodeLensInvalidation();

	@Override
	default int getPriority() {
		return 0;
	}
}
