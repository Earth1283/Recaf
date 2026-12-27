package software.coley.recaf.ui.control.richtext.inlay;

import jakarta.annotation.Nonnull;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import software.coley.recaf.ui.control.richtext.linegraphics.AbstractTextBoundLineGraphicFactory;
import software.coley.recaf.ui.control.richtext.linegraphics.LineContainer;
import software.coley.recaf.ui.control.richtext.linegraphics.LineGraphicFactory;

import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Graphic factory that renders quiet {@link InlayHint} labels at the end of source lines.
 */
public class InlayHintGraphicFactory extends AbstractTextBoundLineGraphicFactory {
	private final BooleanSupplier hoverOnlySupplier;

	public InlayHintGraphicFactory() {
		this(() -> false);
	}

	public InlayHintGraphicFactory(@Nonnull BooleanSupplier hoverOnlySupplier) {
		super(LineGraphicFactory.P_LINE_INLAY_HINTS);
		this.hoverOnlySupplier = hoverOnlySupplier;
	}

	@Override
	public void apply(@Nonnull LineContainer container, int paragraph) {
		if (editor == null)
			return;
		InlayHintTracking tracking = (InlayHintTracking) editor.getComponent(InlayHintTracking.COMPONENT_KEY);
		if (tracking != null && !tracking.getItemsOnLine(paragraph + 1).isEmpty())
			super.apply(container, paragraph);
	}

	@Override
	protected void apply(@Nonnull StackPane pane, int paragraph) {
		if (editor == null)
			return;
		InlayHintTracking tracking = (InlayHintTracking) editor.getComponent(InlayHintTracking.COMPONENT_KEY);
		if (tracking == null)
			return;
		List<InlayHint> hints = tracking.getItemsOnLine(paragraph + 1);
		if (hints.isEmpty())
			return;

		int lineLength = editor.getCodeArea().getParagraph(paragraph).length();
		double toEnd = editor.computeWidthUntilCharacter(paragraph, lineLength);
		boolean hoverOnly = hoverOnlySupplier.getAsBoolean();

		HBox box = new HBox(6);
		box.setAlignment(Pos.CENTER_LEFT);
		box.setManaged(false);
		box.setMouseTransparent(true);
		box.setPrefWidth(Region.USE_PREF_SIZE);
		box.setMinWidth(Region.USE_PREF_SIZE);
		box.setMaxWidth(Region.USE_PREF_SIZE);
		box.setTranslateX(toEnd + 14);
		box.setTranslateY(0);

		for (InlayHint hint : hints) {
			Label label = new Label(hint.text());
			label.getStyleClass().addAll("inlay-hint", hint.kind().getStyleClass());
			if (hoverOnly)
				label.getStyleClass().add("inlay-hint-mode-hover");
			box.getChildren().add(label);
		}
		pane.getChildren().add(box);
	}
}
