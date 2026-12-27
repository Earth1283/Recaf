package software.coley.recaf.ui.pane.editing.jvm;

import jakarta.annotation.Nonnull;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import software.coley.observables.ObservableBoolean;
import software.coley.observables.ObservableInteger;
import software.coley.observables.ObservableObject;
import software.coley.recaf.config.BasicConfigContainer;
import software.coley.recaf.config.BasicConfigValue;
import software.coley.recaf.config.ConfigGroups;
import software.coley.recaf.services.source.AstMapper;
import software.coley.recaf.ui.control.richtext.Editor;
import software.coley.recaf.ui.pane.editing.android.AndroidDecompilerPane;
import software.coley.recaf.util.DevDetection;

/**
 * Config for {@link JvmDecompilerPane} and {@link AndroidDecompilerPane}.
 *
 * @author Matt Coley
 */
@ApplicationScoped
public class DecompilerPaneConfig extends BasicConfigContainer {
	private final ObservableInteger timeoutSeconds = new ObservableInteger(60);
	private final ObservableBoolean useMappingAcceleration = new ObservableBoolean(false);
	private final ObservableBoolean showInlayHints = new ObservableBoolean(true);
	private final ObservableObject<InlayHintMode> inlayHintMode = new ObservableObject<>(InlayHintMode.SUBTLE);
	private final ObservableInteger hoverDelayMs = new ObservableInteger(850);
	private final ObservableBoolean showCodeLensReferences = new ObservableBoolean(true);
	private final ObservableBoolean showCodeLensComments = new ObservableBoolean(true);

	@Inject
	public DecompilerPaneConfig() {
		super(ConfigGroups.SERVICE_UI, "decompile-pane" + CONFIG_SUFFIX);
		addValue(new BasicConfigValue<>("timeout-seconds", int.class, timeoutSeconds));
		addValue(new BasicConfigValue<>("mapping-acceleration", boolean.class, useMappingAcceleration));
		addValue(new BasicConfigValue<>("inlay-hints", boolean.class, showInlayHints));
		addValue(new BasicConfigValue<>("inlay-hint-mode", InlayHintMode.class, inlayHintMode));
		addValue(new BasicConfigValue<>("hover-delay-ms", int.class, hoverDelayMs));
		addValue(new BasicConfigValue<>("codelens-references", boolean.class, showCodeLensReferences));
		addValue(new BasicConfigValue<>("codelens-comments", boolean.class, showCodeLensComments));
	}

	/**
	 * @return Decompilation timeout in seconds.
	 */
	@Nonnull
	public ObservableInteger getTimeoutSeconds() {
		return timeoutSeconds;
	}

	/**
	 * @return Flag indicating if {@link AstMapper} should be used to update {@link Editor#getText()}
	 * instead of decompiling the new remapped class. Generally faster, but can be inaccurate in some edge cases.
	 */
	@Nonnull
	public ObservableBoolean getUseMappingAcceleration() {
		return useMappingAcceleration;
	}

	/**
	 * @return {@code true} to display AST-derived inlay hints at the end of decompiled Java lines.
	 */
	@Nonnull
	public ObservableBoolean getShowInlayHints() {
		return showInlayHints;
	}

	/**
	 * @return Display mode for inline inlay hints ({@link InlayHintMode#SUBTLE}, {@link InlayHintMode#HOVER}, or {@link InlayHintMode#OFF}).
	 */
	@Nonnull
	public ObservableObject<InlayHintMode> getInlayHintMode() {
		return inlayHintMode;
	}

	/**
	 * @return Deliberate rest delay (in milliseconds) before showing editor hover tooltips.
	 */
	@Nonnull
	public ObservableInteger getHoverDelayMs() {
		return hoverDelayMs;
	}

	/**
	 * @return {@code true} to display CodeLens reference counts above declarations.
	 */
	@Nonnull
	public ObservableBoolean getShowCodeLensReferences() {
		return showCodeLensReferences;
	}

	/**
	 * @return {@code true} to display CodeLens comment previews above declarations.
	 */
	@Nonnull
	public ObservableBoolean getShowCodeLensComments() {
		return showCodeLensComments;
	}

	/**
	 * Display mode for AST-derived inlay hints.
	 */
	public enum InlayHintMode {
		SUBTLE("Subtle monochrome"),
		HOVER("Hover & active line"),
		OFF("Off");

		private final String label;

		InlayHintMode(@Nonnull String label) {
			this.label = label;
		}

		@Override
		public String toString() {
			return label;
		}
	}
}
