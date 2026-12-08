package software.coley.recaf.ui.control.richtext.codelens;

import jakarta.annotation.Nonnull;
import javafx.beans.binding.Bindings;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import software.coley.recaf.ui.control.VirtualizedScrollPaneWrapper;
import software.coley.recaf.ui.control.richtext.Editor;
import software.coley.recaf.ui.control.richtext.linegraphics.AbstractLineGraphicFactory;
import software.coley.recaf.ui.control.richtext.linegraphics.LineContainer;
import software.coley.recaf.ui.control.richtext.linegraphics.LineGraphicFactory;
import software.coley.recaf.util.FxThreadUtil;
import software.coley.recaf.util.SceneUtils;

import java.util.List;

/**
 * Graphic factory that renders clickable {@link CodeLensItem} headers above declaration lines.
 */
public class CodeLensGraphicFactory extends AbstractLineGraphicFactory {
	private static final double HEADER_HEIGHT = 18;
	private Editor editor;

	public CodeLensGraphicFactory() {
		super(LineGraphicFactory.P_LINE_CODELENS);
	}

	@Override
	public void install(@Nonnull Editor editor) {
		this.editor = editor;
	}

	@Override
	public void uninstall(@Nonnull Editor editor) {
		this.editor = null;
	}

	@Override
	public void apply(@Nonnull LineContainer container, int paragraph) {
		if (editor == null)
			return;
		CodeLensTracking tracking = (CodeLensTracking) editor.getComponent(CodeLensTracking.COMPONENT_KEY);
		if (tracking == null)
			return;
		List<CodeLensItem> items = tracking.getItemsOnLine(paragraph + 1);
		if (items.isEmpty())
			return;

		StackPane stack = new StackPane();
		stack.setManaged(false);
		stack.setPrefWidth(0);
		stack.setPickOnBounds(false);
		container.addHorizontal(stack);

		FxThreadUtil.delayedRun(0, () -> {
			if (editor == null || paragraph >= editor.getCodeArea().getParagraphs().size())
				return;

			SceneUtils.getParentOfTypeLater(container, VirtualizedScrollPaneWrapper.class).whenComplete((parentScroll, error) -> {
				ObservableValue<? extends Number> translateX;
				if (parentScroll != null) {
					translateX = Bindings.add(container.widthProperty(), parentScroll.horizontalScrollProperty().negate());
				} else {
					translateX = container.widthProperty();
				}
				stack.translateXProperty().bind(translateX);
			});

			int lineLen = editor.getCodeArea().getParagraph(paragraph).length();
			int indentCol = Math.min(Math.max(0, items.getFirst().indentColumn()), lineLen);
			double indentWidth = editor.computeWidthUntilCharacter(paragraph, indentCol);

			HBox box = new HBox(10);
			box.getStyleClass().add("codelens-bar");
			box.setAlignment(Pos.CENTER_LEFT);
			box.setManaged(false);
			box.setPickOnBounds(false);
			box.setPrefWidth(Region.USE_PREF_SIZE);
			box.setMinWidth(Region.USE_PREF_SIZE);
			box.setMaxWidth(Region.USE_PREF_SIZE);
			box.setPrefHeight(HEADER_HEIGHT);
			box.setTranslateX(indentWidth);
			box.setTranslateY(-HEADER_HEIGHT);

			for (CodeLensItem item : items) {
				Label label = new Label(item.text());
				label.getStyleClass().addAll("codelens-item", item.kind().getStyleClass());
				if (item.onClick() != null) {
					label.setCursor(Cursor.HAND);
					label.setOnMouseClicked(e -> {
						e.consume();
						item.onClick().run();
					});
				}
				box.getChildren().add(label);
			}
			stack.getChildren().add(box);
		});
	}
}
